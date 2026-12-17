# Практика 6. Интеграционные тесты СМП

## 1. Граница уровней: unit (практика 4) и интеграционные тесты (практика 6)

| Сервис | Осталось в unit-тестах | Перенесено в интеграционные тесты | Почему так |
|---|---|---|---|
| **Authorization** | `AuthServiceImplTest`: ветвление статусов и срока карты, маппинг ошибок CMS, ретраи конфликта ключей, поведение при заданном ответе `upsertLimitUsage` (мок возвращает `1` или `0`) | `LimitUsageRepositoryIT`: вызов `LimitUsageRepository.upsertLimitUsage` на реальном PostgreSQL (`INSERT ... ON CONFLICT (pan, usage_date) DO UPDATE ... WHERE ...`) | Мок проверяет ветку кода при `0`/`1`, но не сам нативный SQL, ключ `(pan, usage_date)` и атомарную проверку дневного и месячного лимитов |
| **Card Management** | `CardServiceImplTest`, `CardTest`, `ReservationTest`, `CardGeneratorServiceTest`, `LuhnValidatorTest`: бизнес-логика резерва, отката, генерации PAN и ретраев при `PanCollisionException` | `CardRepositoryIT`: сохранение и чтение `Card` через `CardRepositoryPersistenceAdapter`, мапперы `CardPersistenceMapper`/`CardExpiryDateMapper`, `PanCollisionException`, переиспользование PAN удалённой карты, миграции `V5.1`–`V5.8` | Unit-тесты мокали `CardRepository`. Настоящая БД нужна для проверки маппинга, частичного индекса `V5.8` и фильтра `@SQLRestriction` |
| **Transaction Logger** | - | `PoisonMessageIT`: доставка в `transaction-log`, отказ десериализации битого JSON в `TransactionRequest`, маршрутизация в `transaction-log-dlq`, сохранение следующей валидной транзакции в PostgreSQL | Топология брокера, `MessageConversionException`, отбраковка с `requeue=false` и заголовки `x-death` требуют реального RabbitMQ |
| **Switch -> цепочка** | `RouteServiceTest`, `LoggerClientTest`, `AuthorizationClientTest`, `RoutingServiceTest`, `AuthorizationRequestNormalizerTest`: выбор `issuerId`, fallback/rollback на моках | `TransactionChainIT`: сквозной проход `APPROVED` через Switch, Authorization, Card Management и Transaction Logger с проверкой следов во всех трёх БД и стабами WireMock | Моки проверяют отдельные классы Switch, но не HTTP-клиенты, сериализацию DTO, конфиги, схему БД и итоговое состояние в 3 базах |

### Почему H2 это не поймал бы

При попытке перенести `CardRepositoryIT` на H2 (`MODE=PostgreSQL`) схема и диалект расходятся с продовым PostgreSQL:

1. **Миграции и очистка не проходят**: `V5.1`–`V5.7` в H2 выполняются, но на `V5.8__optimize_indexes_by_ignoring_unused_data.sql` H2 падает с синтаксической ошибкой на предикате `WHERE` в `CREATE UNIQUE INDEX uk_cards_pan ON cards (pan) WHERE cards.status != 'DELETED'`. Очистка `TRUNCATE cards RESTART IDENTITY CASCADE` в `@BeforeEach` в H2 также не поддерживается (нужен `TRUNCATE TABLE` без `CASCADE`)
2. **Искажённая схема при `ddl-auto: create-drop`**: если отключить Flyway и адаптировать очистку под H2, Hibernate генерирует таблицу по аннотациям `CardEntity` (`@Column(unique = true)` и `@Index(unique = true)`) с **безусловной** уникальностью `pan`. В такой конфигурации *round-trip* и *запрет дубликата активного PAN* (`PanCollisionException`) на H2 проходят, а *повторное использование PAN после soft-delete* (`DELETED`) ошибочно падает с `PanCollisionException` вместо успеха по индексу из `V5.8`

---

## 2. Persistence-checklist

| Проверка | Где покрыто | Что проверяется |
|---|---|---|
| **Round-trip** | `CardRepositoryIT.persistsAllCardFieldsAcrossTransactions` | Сохранение `Card` и чтение по `pan` в отдельной транзакции; сравнение всех полей карты |
| **Ограничения целостности** | `CardRepositoryIT`, `LimitUsageRepositoryIT`, `TransactionChainIT` | Частичный индекс `uk_cards_pan` (`PanCollisionException` на второй активный PAN, разрешение для PAN со статусом `DELETED` при сохранении удалённой строки в БД); `UNIQUE(pan, usage_date)` в `limit_usage`; запись в `reservations` и уменьшение `available_balance` в `cards` |
| **Миграции на чистой БД** | `CardRepositoryIT`, `LimitUsageRepositoryIT`, `PoisonMessageIT`, `TransactionChainIT` | `card-management`: `V5.1`–`V5.8` при `ddl-auto=validate`; `transaction-logger`: `V1`–`V2` при `ddl-auto=validate`; `authorization`: таблица `limit_usage` создаётся Hibernate (`ddl-auto: update`), Flyway применяет `V3.1__create_rrn_seq.sql` (`rrn_seq`) |
| **Диалектные запросы** | `LimitUsageRepositoryIT` | Нативный PostgreSQL `INSERT ... ON CONFLICT (pan, usage_date) DO UPDATE` с агрегацией по месяцу (`DATE_TRUNC`): первичная вставка, отказ на первом `INSERT` сверх `dailyLimit`, инкремент до границы дневного лимита и отказ при превышении, перенос суммы на другой день месяца, отказ по месячному лимиту и сброс в новом месяце |
| **Транзакционность** | `CardRepositoryIT`, `LimitUsageRepositoryIT`, `TransactionChainIT` | Arrange / Act / Assert разделены на независимые транзакции через `TransactionTemplate` (или отдельные JDBC-соединения в сквозном тесте) |
| **Асинхронная запись и DLQ** | `TransactionChainIT`, `PoisonMessageIT` | Публикация в `smp.transactions` (`transaction.log`) и запись в `transactions` через Awaitility; немедленный reject битого JSON на первой доставке без повторов (`x-death`) в `transaction-log-dlq`, пустая очередь `transaction-log` и обработка следующей валидной транзакции |

---

## 3. Стратегия изоляции и детерминизма

- Жизненный цикл контейнеров: в каждом `*IT`-классе контейнеры объявлены `static` (`@Container`). Один контейнер на класс выполняется заметно быстрее, чем пересоздание перед каждым методом, и при этом каждый класс изолирован и запускается независимо. В `TransactionChainIT` контейнеры объединены в общую сеть, которая закрывается после остановки контейнеров
- Очистка данных в `@BeforeEach`: выполняется до теста, а не в `@AfterEach`, чтобы падение одного теста не портило состояние следующему. Для БД используется нативный `TRUNCATE ... RESTART IDENTITY CASCADE`, а не `deleteAll()` Spring Data: на `CardEntity` висит `@SQLRestriction("status <> 'DELETED'")`, поэтому JPA-репозиторий не видит мягко удалённые строки и не сможет их удалить. В `CardRepositoryIT` и `TransactionChainIT` таблица `cards` транкейтится отдельно от справочника `bin_issuers` из `V5.2`. Очереди очищаются через `purgeQueue`, стабы WireMock сбрасываются
- Уникальные бизнес-ключи и время: репозиторные и DLQ-тесты генерируют свои `PAN`, `STAN`, `RRN`, `messageId` и `UUID`. В `TransactionChainIT` `STAN` генерируется на каждый прогон, `PAN` создаётся через `POST /api/cards` в CMS, а `RRN` выдаёт Authorization; дата для `limit_usage` берётся в `ZoneOffset.UTC`, как и в `AuthServiceImpl`
- Правило трёх транзакций: на классах `@DataJpaTest` стоит `@Transactional(propagation = Propagation.NOT_SUPPORTED)` вместо тестовой транзакции по умолчанию (иначе откат в конце скрывает ошибки коммита, сброса буфера и ограничений), а шаги разделены через `TransactionTemplate`
- Асинхронные ожидания и DLQ: используется только `Awaitility` (`atMost` 5 с, опрос каждые 100 мс), без `Thread.sleep`. В `TransactionChainIT` публикация в `smp.transactions` проверяется через временную exclusive-очередь наблюдателя без конкуренции с `transaction-logger`. В `PoisonMessageIT` учтены обе особенности DLQ: содержимое `transaction-log-dlq` (TTL 60 секунд в конфигурации Switch) читается сразу через Awaitility, а DLX/DLQ/привязка декларируются в тестовой конфигурации, так как в самом `transaction-logger` они не объявлены

---

## 4. Схема сквозного прохода (задание 3)

```mermaid
flowchart LR
    IT["TransactionChainIT"] -->|POST /api/cards| C["Card Management (контейнер)"]
    IT -->|POST /api/internal/route| S["Switch (контейнер)"]
    S -->|POST /api/internal/authorize| A["Authorization (контейнер)"]
    A -->|GET / reserve| C
    A -->|GET /api/bin/400000| BIN["BIN Lookup (unmanaged, WireMock)"]
    S -->|POST /api/simulator/merchant/fee| MA["Merchant Acquirer (unmanaged, WireMock)"]
    S -->|smp.transactions / transaction.log| MQ["RabbitMQ (managed, контейнер)"]
    MQ -->|transaction-log| L["Transaction Logger (контейнер)"]
    MQ -->|observerQueue| IT
    C --> CDB[("PostgreSQL managed: card_management")]
    A --> AUDB[("PostgreSQL managed: authorization")]
    L --> LDB[("PostgreSQL managed: transaction_logger")]
    IT -.->|reservations, cards| CDB
    IT -.->|limit_usage| AUDB
    IT -.->|Awaitility: transactions| LDB
```

---

## 5. Запуск и проверка

Интеграционные тесты запускаются одной командой через профиль `integration-tests` (выделен отдельно от профилей сервисов в лёгком `ci.yml`, чтобы юнит-пайплайн не требовал Docker):

```bash
mvn -B -f services/pom.xml -Pintegration-tests verify
```

Локально два последовательных прогона этой команды без `clean` прошли успешно: 10 интеграционных тестов в 4 классах, 170 unit-тестов и Checkstyle без нарушений. В workflow [integration-tests.yml](../../.github/workflows/integration-tests.yml) эта команда также настроена на два последовательных запуска на одном runner'е
