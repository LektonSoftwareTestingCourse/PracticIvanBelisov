# Финальная тестовая стратегия СМП

## 1. Контекст и цель тестирования

Для покупки проверяем три результата. Клиент получает правильный код. В базе резерв и расход лимита соответствуют решению. В журнале остаётся одна запись об операции. Если Gateway вернул отказ, а деньги заблокированы, проверка провалена даже при правильном коде ответа.

В [стратегии практики 2](../practice-2/test-strategy.md) приоритет получили баланс, лимиты и защита от повторного резервирования. План включал путь от терминала до дашборда и исключал нагрузку. К декабрю появились отдельные проверки SQL, доставки сообщений и локальный smoke. Сквозные сценарии заканчиваются на состоянии БД, журнале или уведомлении. Отображение в браузере остаётся за границей этих проверок.

В практике 2 нагрузку исключили по двум причинам. Для неё нужен отдельный стенд, а проверка остатка и списание не атомарны, поэтому ожидались гонки. Первая причина снята, для smoke поднимается отдельный проект Compose. Вторая учтена в профиле: 50 карт и 5 TPS со случайным выбором карты проверяют обычный поток, а не одновременные покупки по одной карте. Гонка вынесена в риск R-6.

| Этап | Что можно подтвердить |
|---|---|
| 1. Стенд | [Smoke](../../scripts/smoke-test.sh) проверяет доступность компонентов. Отдельного отчёта о прогоне практики 1 в ветке нет. |
| 2. Проектирование | [24 исходных случая](../practice-2/test-design.md), [чек-листы](../practice-2/checklists.md) и модели PICT для [авторизации](../practice-2/pict/model.txt) и [карт](../practice-2/pict/model_cms.txt) задают границы и комбинации. |
| 3. Архитектура | Из [39 запланированных случаев](../practice-3-pyramid/test-cases.md) 21 отнесён к API и интеграциям. [Схемы](../practice-3-pyramid/architecture/a4-sequence.md) показывают точки проверки между резервом и подтверждением публикации. |
| 4. Unit | 217 выполнений JUnit 5 в четырёх модулях. Проверяем ветвление на заданных ответах зависимостей. [CI][ci] |
| 5. API | [309 выполнений в 26 классах][api], включая параметризацию и проверки известных расхождений. [Прогон API][api-ci] |
| 6. Интеграции | [10 тестов в четырёх классах][it] с PostgreSQL, RabbitMQ и WireMock. [Два прохода на одном runner][it-ci] |
| 7. E2E | [Пять сценариев TestNG][e2e] в Docker Compose, включая отказ брокера. [Прогон обычной сборки][e2e-ci] |

**Критерии выхода.** В [плане](../practice-2/test-plan.md) заданы 95% успешных проверок, полное покрытие требований ядра и пар PICT, отсутствие открытых Blocker и Critical. Все четыре указанных запуска на `main` успешны, но требования и пары PICT не связаны с конкретными проверками, а по известным отклонениям нет решений. Поэтому подтвердить все критерии пока нельзя.

## 2. Карта покрытия

В ячейках указаны проверки конкретного свойства. Пустая ячейка означает, что отдельного доказательства на этом уровне нет. В нагрузке проверен только поток обычных покупок.

| Требование / сервис | Unit | API | Интеграционные | E2E | Нагрузка |
|---|---|---|---|---|---|
| Gateway, формат запроса и ограничение частоты | [Валидатор][TransactionRequestValidatorTest], [фильтр][TransactionRateLimitFilterTest] | [Валидация][TransactionValidationTest], [429][GatewayRateLimitTest] | | | |
| Switch, маршрутизация и неизвестный BIN | [Выбор маршрута][RouteServiceTest] | [Маршрут][SwitchRouteTest], [14][BusinessDeclineTest] | | | |
| CMS, выпуск, чтение и удаление карт | [Лун][LuhnValidatorTest], [генератор][CardGeneratorServiceTest] | [Создание][CardCreateTest], [CRUD][CardReadUpdateDeleteTest] | [Индекс и soft-delete][CardRepositoryIT] | | |
| Authorization -> CMS, одобрение и резерв | [Решение][AuthServiceImplTest], [резерв][CardServiceImplTest] | [Покупка][TransactionApprovalTest] | [Три БД][TransactionChainIT] | [SC-001][PurchaseApprovedE2eTest] | [Ответы 00][load] |
| Недостаточно средств, отказ 51 | [Баланс][AuthServiceImplTest] | [Граница суммы][BusinessDeclineTest] | | [SC-002][InsufficientFundsE2eTest] | |
| Дневной и месячный лимиты, отказ 61 | [Ответ репозитория][AuthServiceImplTest] | [Накопление][BusinessDeclineTest] | [SQL и смена месяца][LimitUsageRepositoryIT] | [SC-003, день][LimitExceededE2eTest] | |
| Статус и срок карты | [Каскад][AuthServiceImplTest] | [Граница месяца][BusinessDeclineTest] | | | |
| Возврат и повтор по тому же RRN | [Состояние резерва][ReservationTest] | [Откат][AuthorizationRollbackTest] | | [SC-004][RefundE2eTest] | |
| Сбой публикации, компенсация резерва | [Отказ логирования][RouteServiceTest] | | | [SC-005][BrokerFailureE2eTest] | |
| Switch -> RabbitMQ -> Logger, доставка и повтор | [Публикация][LoggerClientTest] | [Повторная доставка][TransactionLogRedeliveryTest], [поиск][TransactionSearchTest] | [Запись][TransactionChainIT], [DLQ][PoisonMessageIT] | [SC-001][PurchaseApprovedE2eTest], [SC-003][LimitExceededE2eTest] | [Сверка журнала][load] |
| CMS -> Notification, события резерва и возврата | | | | [SC-001][PurchaseApprovedE2eTest], [SC-004][RefundE2eTest] | |
| Bin Lookup, эмитент по BIN | [Ответ и его отсутствие][AuthServiceImplTest] | [Известный и неизвестный BIN][BinLookupTest] | | | |
| Merchant Acquirer, генерация и комиссия | | [Запуск и комиссия][MerchantSimulatorTest] | | | |
| Terminal Simulator, генерация и остановка | | [Управление][TerminalSimulatorTest] | | | [Фактический TPS][load] |
| Dashboard, статистика и последние операции | | [HTTP API][DashboardTest] | | | |

## 3. Карта рисков

Вероятность оцениваю по условиям возникновения. Высокая означает повторяемое поведение на обычной последовательности, средняя требует определённых входов или повтора операции, низкая требует отказа инфраструктуры. Влияние критическое при прямой потере или блокировке денег, высокое при неверном отказе или потере данных для сверки, среднее при расхождении не больше копейки на операцию. Оценки качественные. Частоту дефектов учебной сборки на обычную не переношу.

| ID | Событие и последствие | Вероятность | Влияние | Обоснование | Чем закрыт |
|---|---|---|---|---|---|
| R-1 | Отказ 51 оставляет резерв, клиент теряет доступ к деньгам | Средняя | Критическое | Достаточно покупки сверх остатка и ошибки в порядке проверок, как в BR-001. | [Ветка до лимитов][AuthServiceImplTest], [SC-002][InsufficientFundsE2eTest] |
| R-2 | Отказ 61 расходует лимит и блокирует следующую допустимую покупку | Средняя | Высокое | Ошибка проявляется при накоплении расхода за несколько покупок. | [SQL][LimitUsageRepositoryIT], [SC-003][LimitExceededE2eTest] |
| R-3 | Повторный возврат дважды зачисляет сумму | Средняя | Критическое | При потере первого ответа клиент может повторить запрос с тем же RRN. | [Повтор][AuthorizationRollbackTest], [SC-004][RefundE2eTest] для последовательных запросов |
| R-4 | Недоступность брокера оставляет деньги в резерве без записи в журнале | Низкая | Критическое | Для этого должны совпасть сбой публикации после одобрения и неудача компенсации. | [Switch][RouteServiceTest], [SC-005][BrokerFailureE2eTest] частично, двойной сбой не закрыт |
| R-5 | Журнал теряет отказ, спорную операцию нельзя восстановить | Низкая | Высокое | При сбое публикации [Switch](../../services/switch/src/main/java/com/processing/service/RouteService.java#L87) откатывает только одобренную покупку. Отказ он возвращает клиенту без записи в журнал и без повторной публикации. | [SC-003][LimitExceededE2eTest] при работающем брокере. [Unit-тест][RouteServiceTest] закрепляет ответ без записи, риск остаётся |
| R-6 | При двух одновременных покупках отказ в резерве может увеличить расход лимита и помешать следующей покупке | Средняя | Высокое | Обе операции могут прочитать один остаток, а [Authorization](../../services/authorization/src/main/java/com/processing/authorization/services/AuthServiceImpl.java#L125) обновляет лимиты до вызова CMS. | [Unit-тест][AuthServiceImplTest] проверяет ответ при отказе CMS. Состояние БД после двух конкурентных запросов не проверено |
| R-7 | После отката деньги доступны, но лимит исчерпан и следующая покупка получает 61 | Высокая | Высокое | [D-18][api] воспроизводится при обычном откате покупки на сумму лимита. | [Проверка текущего поведения][AuthorizationRollbackTest], риск остаётся |
| R-8 | Покупка одобрена, но доступный баланс не уменьшился | Средняя | Среднее | В [D-12][api] для суммы 0,4 копейки получен APPROVED с RRN, а баланс остался равен 1 000 копеек. Баланс хранится в целых копейках, поэтому за одну операцию теряется не больше половины копейки. | [API-тест][TransactionApprovalTest] проверяет ответ и баланс, но не таблицу `reservations`. Риск остаётся |

Для R-6 важно различать защиту баланса и учёт лимита. При [резервировании](../../services/card-management/src/main/java/com/processing/cardmanagement/services/CardServiceImpl.java#L198) CMS берёт [блокировку на запись](../../services/card-management/src/main/java/com/processing/cardmanagement/repositories/CardJpaRepository.java#L20) и [повторно проверяет остаток](../../services/card-management/src/main/java/com/processing/cardmanagement/models/Card.java#L103). Двойное списание не установлено. Проверить нужно, останется ли в `limit_usage` сумма отклонённой операции.

## 4. Сводка дефектов

Все четыре отчёта относятся к [сборке с внесёнными дефектами][e2e]. В столбце «Звено» указано первое место, где результат разошёлся с ожидаемым.

| ID | Что произошло | Severity | Звено | Статус |
|---|---|---|---|---|
| [BR-001][br1] | При отказе 51 на сумму 1 500 баланс 1 000 стал -500, появился резерв | Critical | Данные | Воспроизведён 3/3, SC-002 |
| [BR-003][br3] | Повторный возврат вернул HTTP 200 вместо 409. Баланс стал 11 500 вместо 10 000, ушло второе уведомление | Critical | Ответ, затем данные и след | Воспроизведён 3/3, SC-004 |
| [BR-002][br2] | Отказ 61 увеличил расход с 6 000 до 11 000 | Major | Данные | Воспроизведён 3/3, SC-003 |
| [BR-004][br4] | В журнале осталась только первая, одобренная покупка. Отказ 61 потерян | Major | Асинхронный след | Найден при разборе SC-003, воспроизведён 3/3 |

Итого два Critical и два Major. По первому нарушенному звену один дефект в ответе, два в данных и один в следе. При проверке только HTTP-ответов три из четырёх остались бы незамеченными.

На обычной сборке проходят все пять сценариев. Из пяти внесённых дефектов найдено четыре. Расхождения D-01 - D-37 из [практики 5][api] в этот подсчёт не входят.

## 5. Метрики

### Allure

Отчёты собираются в CI, историю между запусками ветки переносит [общий шаг](../../.github/actions/allure/action.yml). На Trend видны оба запуска.

| Набор | Первый запуск | Второй запуск | Отчёт с Trend |
|---|---|---|---|
| Unit | [№ 18](https://github.com/LektonSoftwareTestingCourse/PracticIvanBelisov/actions/runs/51688784901) | [№ 19](https://github.com/LektonSoftwareTestingCourse/PracticIvanBelisov/actions/runs/51690167716) | [allure-report-unit](https://github.com/LektonSoftwareTestingCourse/PracticIvanBelisov/actions/runs/51690167716/artifacts/17811355007) |
| E2E | [№ 3](https://github.com/LektonSoftwareTestingCourse/PracticIvanBelisov/actions/runs/51688784796) | [№ 4](https://github.com/LektonSoftwareTestingCourse/PracticIvanBelisov/actions/runs/51690974807) | [allure-report-e2e](https://github.com/LektonSoftwareTestingCourse/PracticIvanBelisov/actions/runs/51690974807/artifacts/17810972576) |

Скриншоты локальных прогонов: [unit, 217/217](img/allure-unit.png) и [E2E, 5/5](img/allure-e2e.png).

### Покрытие ветвей по данным Actions

Доля покрытых ветвей взята из отчётов JaCoCo каждого запуска. В скобках число покрытых ветвей и их общее количество.

У трёх других модулей в джобе `java-services` нет unit-тестов, поэтому нет и отчётов JaCoCo. `terminal-simulator` и `merchant-acquirer` проверяются на уровне API ([терминал][TerminalSimulatorTest], [эквайер][MerchantSimulatorTest]), `transaction-logger` - интеграционным [PoisonMessageIT][PoisonMessageIT].

| Запуск CI Pipeline | Gateway | Switch | Authorization | Card Management |
|---|---:|---:|---:|---:|
| [50151147770 · practice-6](https://github.com/LektonSoftwareTestingCourse/PracticIvanBelisov/actions/runs/50151147770) | 31,93% (53/166) | 86,11% (62/72) | 17,59% (19/108) | 66,04% (70/106) |
| [50151289460 · practice-7](https://github.com/LektonSoftwareTestingCourse/PracticIvanBelisov/actions/runs/50151289460) | 31,93% (53/166) | 86,11% (62/72) | 17,59% (19/108) | 66,04% (70/106) |
| [50151316482 · main][ci] | 31,93% (53/166) | 86,11% (62/72) | 17,59% (19/108) | 66,04% (70/106) |

За три запуска покрытие не изменилось: это разные ветки с одинаковым результатом unit-тестов, а API, интеграционные и E2E-тесты в счётчики не входят. Слабее всего покрыт Authorization. В нём пропущены 36 ветвей `CardManagementClientImpl`, от которого зависит решение о резерве, с них и стоит начать. Высокая доля тоже не гарантия: в Switch 86,11%, но на сборке с дефектами отказ не дошёл до журнала (BR-004). SQL репозиториев [исключён из JaCoCo](../../services/pom.xml), его проверяем [на PostgreSQL][LimitUsageRepositoryIT].

### Нагрузочный smoke

За [305 секунд измерения][load] прошли 1 522 покупки: p95 33,6 мс, ошибок 0%, 4,990 TPS при цели 5. Все записи дошли до журнала, очередь не росла. Одновременные покупки по одной карте и предел производительности не проверялись. Данные и скрипты лежат в [load](load).

## 6. Что осталось непроверенным

| Пробел | Почему остался | Остаточный риск |
|---|---|---|
| Конкурентные покупки и два одновременных возврата по одной карте | SC-004 повторяет возврат последовательно, при smoke карты выбираются случайно | R-3, R-6. Возможны повторное зачисление при возврате или лишний расход лимита после отказа |
| Отказ публикации вместе с недоступностью CMS при компенсации | SC-005 останавливает только RabbitMQ. Отказ отката задаётся на моках | R-4. Резерв может зависнуть без записи у логгера |
| Отказ в покупке при недоступном брокере | SC-005 останавливает брокер только перед одобренной покупкой | R-5. Клиент получит отказ, которого нет в журнале |
| Все отказы на сборке с дефектами | В набор из пяти сценариев не вошли 14, 54, 05 и месячный лимит. Часть есть на уровне API и SQL | Пятый дефект не локализован. В одном из звеньев возможно расхождение при другом отказе |
| Долгая остановка потребителя и последующая сверка всего потока | [DLQ][PoisonMessageIT] проверяет испорченное сообщение, smoke идёт с работающим логгером | R-5. Восстановление без потерь и повторов после накопления очереди не доказано |
| Обновление дашборда в браузере и права доступа | Проверки ограничены HTTP API, тестовыми картами и локальным контуром | Оператор может не увидеть новую операцию. Разграничение доступа к данным не оценивалось |
| Полное выполнение моделей PICT | Нет привязки каждой строки [авторизации](../practice-2/pict/cases.txt) и [CMS](../practice-2/pict/cases_cms.txt) к фактическому прогону | Неизвестно, какие сочетания статуса карты, срока и лимитов проверены вместе |

## 7. Рекомендации

| Приоритет и основание | Действие | Как проверить эффект |
|---|---|---|
| 1. R-7, лимит после компенсации | Разделить клиентский возврат и технический reversal. Для reversal из ТЗ 04 проверить повторную покупку на границе лимита и исправить восстановление счётчиков | После отмены расход возвращается к исходному значению, повторная покупка не получает ложный 61 |
| 2. R-3, R-6, одновременные операции | Одновременно провести две покупки по 700 с карты, где остаток 1 000, а лимиты выше 1 400. Затем одновременно отправить два возврата по одному RRN | Одобрена одна покупка, остаток 300, расход лимита 700. Возврат проходит один раз, остаток снова 1 000 |
| 3. R-4, R-5, сбой публикации | Проверить судьбу резерва, если после сбоя публикации недоступна и CMS. Для неотправленных отказов добавить в Switch outbox, как в CMS, но без предела в три попытки | Каждый резерв откатан или отмечен для повторной обработки. Отказ 51 появляется в журнале после восстановления брокера |
| 4. R-2, R-5, скрытый второй дефект | В SC-003 собирать независимые результаты сверки счётчиков и журнала до общего утверждения. Добавить отказ по месячному лимиту | При повторе на учебной сборке отчёт одновременно показывает BR-002 и BR-004, а отсутствие записи можно отличить от задержки |
| 5. R-8, одобрение без изменения баланса | Отклонять дробные суммы в копейках на входе. Обновить [D-12][TransactionApprovalTest] и сверить `reservations` и `limit_usage` в E2E | Для 0,4 ожидается HTTP 400 без резерва и расхода лимита. Для 1 при достаточном остатке баланс уменьшается на 1, есть резерв на 1 |

[api]: ../practice-5/api-test-report.md
[it]: ../practice-6/integration-test-report.md
[e2e]: ../practice-7/e2e-report.md
[load]: load-report.md
[ci]: https://github.com/LektonSoftwareTestingCourse/PracticIvanBelisov/actions/runs/50151316482
[api-ci]: https://github.com/LektonSoftwareTestingCourse/PracticIvanBelisov/actions/runs/50151316299
[it-ci]: https://github.com/LektonSoftwareTestingCourse/PracticIvanBelisov/actions/runs/50151316419
[e2e-ci]: https://github.com/LektonSoftwareTestingCourse/PracticIvanBelisov/actions/runs/50151316404
[br1]: ../practice-7/e2e-report.md#br-001-покупка-при-сумме-больше-баланса-получает-отказ-51-но-сумма-всё-равно-резервируется-на-карте
[br2]: ../practice-7/e2e-report.md#br-002-отказ-61-по-дневному-лимиту-увеличивает-счётчики-использованного-лимита
[br3]: ../practice-7/e2e-report.md#br-003-повторный-возврат-по-тому-же-rrn-принимается-и-возвращает-деньги-второй-раз
[br4]: ../practice-7/e2e-report.md#br-004-отказ-61-по-лимиту-не-записывается-в-transaction-logger
[CardCreateTest]: ../../services/api-tests/src/test/java/com/processing/apitests/cards/CardCreateTest.java
[CardReadUpdateDeleteTest]: ../../services/api-tests/src/test/java/com/processing/apitests/cards/CardReadUpdateDeleteTest.java
[DashboardTest]: ../../services/api-tests/src/test/java/com/processing/apitests/dashboard/DashboardTest.java
[GatewayRateLimitTest]: ../../services/api-tests/src/test/java/com/processing/apitests/gateway/GatewayRateLimitTest.java
[AuthorizationRollbackTest]: ../../services/api-tests/src/test/java/com/processing/apitests/internal/AuthorizationRollbackTest.java
[BinLookupTest]: ../../services/api-tests/src/test/java/com/processing/apitests/internal/BinLookupTest.java
[SwitchRouteTest]: ../../services/api-tests/src/test/java/com/processing/apitests/internal/SwitchRouteTest.java
[TransactionLogRedeliveryTest]: ../../services/api-tests/src/test/java/com/processing/apitests/internal/TransactionLogRedeliveryTest.java
[MerchantSimulatorTest]: ../../services/api-tests/src/test/java/com/processing/apitests/simulator/MerchantSimulatorTest.java
[TerminalSimulatorTest]: ../../services/api-tests/src/test/java/com/processing/apitests/simulator/TerminalSimulatorTest.java
[BusinessDeclineTest]: ../../services/api-tests/src/test/java/com/processing/apitests/transactions/BusinessDeclineTest.java
[TransactionApprovalTest]: ../../services/api-tests/src/test/java/com/processing/apitests/transactions/TransactionApprovalTest.java
[TransactionSearchTest]: ../../services/api-tests/src/test/java/com/processing/apitests/transactions/TransactionSearchTest.java
[TransactionValidationTest]: ../../services/api-tests/src/test/java/com/processing/apitests/transactions/TransactionValidationTest.java
[LimitUsageRepositoryIT]: ../../services/authorization/src/test/java/com/processing/authorization/repositories/LimitUsageRepositoryIT.java
[AuthServiceImplTest]: ../../services/authorization/src/test/java/com/processing/authorization/services/AuthServiceImplTest.java
[ReservationTest]: ../../services/card-management/src/test/java/com/processing/cardmanagement/models/ReservationTest.java
[CardRepositoryIT]: ../../services/card-management/src/test/java/com/processing/cardmanagement/repositories/CardRepositoryIT.java
[CardGeneratorServiceTest]: ../../services/card-management/src/test/java/com/processing/cardmanagement/services/CardGeneratorServiceTest.java
[CardServiceImplTest]: ../../services/card-management/src/test/java/com/processing/cardmanagement/services/CardServiceImplTest.java
[LuhnValidatorTest]: ../../services/card-management/src/test/java/com/processing/cardmanagement/services/LuhnValidatorTest.java
[BrokerFailureE2eTest]: ../../services/e2e-tests/src/test/java/com/processing/e2e/tests/BrokerFailureE2eTest.java
[InsufficientFundsE2eTest]: ../../services/e2e-tests/src/test/java/com/processing/e2e/tests/InsufficientFundsE2eTest.java
[LimitExceededE2eTest]: ../../services/e2e-tests/src/test/java/com/processing/e2e/tests/LimitExceededE2eTest.java
[PurchaseApprovedE2eTest]: ../../services/e2e-tests/src/test/java/com/processing/e2e/tests/PurchaseApprovedE2eTest.java
[RefundE2eTest]: ../../services/e2e-tests/src/test/java/com/processing/e2e/tests/RefundE2eTest.java
[TransactionRateLimitFilterTest]: ../../services/gateway/src/test/java/com/processing/gateway/ratelimit/TransactionRateLimitFilterTest.java
[TransactionRequestValidatorTest]: ../../services/gateway/src/test/java/com/processing/gateway/validation/TransactionRequestValidatorTest.java
[TransactionChainIT]: ../../services/integration-tests/src/test/java/com/processing/integration/TransactionChainIT.java
[LoggerClientTest]: ../../services/switch/src/test/java/com/processing/service/LoggerClientTest.java
[RouteServiceTest]: ../../services/switch/src/test/java/com/processing/service/RouteServiceTest.java
[PoisonMessageIT]: ../../services/transaction-logger/src/test/java/com/processing/transactionlogger/listener/PoisonMessageIT.java
