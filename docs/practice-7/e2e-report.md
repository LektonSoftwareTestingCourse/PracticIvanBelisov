# E2E-отчёт: СМП

## 1. Summary

| Всего сценариев | Пройдено (обычная сборка) | Упало (сборка с дефектами) | Оформлено баг-репортов |
|:---:|:---:|:---:|:---:|
| 5 | 5 | 3 (SC-002, SC-003, SC-004) | 4 |

Каждый сценарий создаёт свою карту через `POST /api/cards`, `stan`, `terminalId` и `merchantId` случайные
Ожидания через Awaitility, `Thread.sleep` нет. Набор прогонялся три раза, один раз в случайном порядке
(`-Dsurefire.runOrder=random`), все прогоны зелёные

Операции и чтение баланса идут через Gateway. Резервы, лимиты и уведомления читаются из PostgreSQL

[Ссылка на прогон](https://github.com/LektonSoftwareTestingCourse/PracticIvanBelisov/actions/runs/48681985904)

## 2. Сценарии

### SC-001: Покупка APPROVED

Класс: `PurchaseApprovedE2eTest`. Обычная сборка: PASS. Сборка с дефектами: PASS

Шаги:

1. Создать карту: баланс 10 000, дневной лимит 50 000, месячный 500 000
2. `POST /api/transactions`: mti 0100, сумма 1 500

Проверки:

- ответ: HTTP 200, `status=APPROVED`, `responseCode=00`, `rrn` из 12 цифр, `authCode` заполнен;
- состояние: `availableBalance=8500`; в `reservations` одна запись с этим `rrn`, суммой 1 500 и статусом
  `RESERVED`; в `limit_usage` `daily_amount=1500` и `monthly_amount=1500`;
- след: у логгера одна запись по карте с тем же `rrn`, `status=APPROVED`, `amount=1500`; в
  `card_notifications` одно уведомление `CardServiceReserveEvent` по карте

### SC-002: Отказ 51 (недостаточно средств)

Класс: `InsufficientFundsE2eTest`. Обычная сборка: PASS. Сборка с дефектами: FAIL (звено «состояние»)

Шаги:

1. Создать карту: баланс 1 000, лимиты 50 000 и 500 000
2. `POST /api/transactions`: сумма 1 500

Проверки:

- ответ: `status=DECLINED`, `responseCode=51`, `declineReason=INSUFFICIENT_FUNDS`, `rrn` и `authCode` пустые
- состояние: `availableBalance=1000`, записей в `reservations` по карте нет, в `limit_usage` оба счётчика 0
- след: у логгера одна запись `DECLINED` с `declineReason=INSUFFICIENT_FUNDS` и `amount=1500`

### SC-003: Отказ 61 (превышен дневной лимит)

Класс: `LimitExceededE2eTest`. Обычная сборка: PASS. Сборка с дефектами: FAIL (звено «состояние»)

Шаги:

1. Создать карту: баланс 100 000, дневной лимит 10 000, месячный 100 000
2. Подготовка: покупка на 6 000, ожидается `APPROVED`
3. Покупка на 5 000: вместе с первой она превышает дневной лимит

Проверки:

- ответ: `status=DECLINED`, `responseCode=61`, `declineReason=EXCEEDS_AMOUNT_LIMIT`, `rrn` пустой
- состояние совпадает с состоянием после первой покупки: `availableBalance=94000`, в `limit_usage`
  `daily_amount=6000` и `monthly_amount=6000`, в `reservations` одна запись с `rrn` первой покупки
- след: у логгера две записи по карте, у записи `DECLINED` `declineReason=EXCEEDS_AMOUNT_LIMIT` и `amount=5000`

### SC-004: Возврат

Класс: `RefundE2eTest`. Обычная сборка: PASS. Сборка с дефектами: FAIL (звено «ответ»)

Шаги:

1. Создать карту: баланс 10 000, лимиты 50 000 и 500 000
2. Подготовка: покупка на 1 500, ожидается `APPROVED`, запомнить `rrn`
3. `POST /api/cards/{pan}/rollback` с телом `{rrn, pan, amount: 1500}`
4. Повторить тот же запрос

Проверки:

- ответ: первый возврат HTTP 200 и `availableBalance=10000` в теле; повторный HTTP 409,
  `error=RollbackAlreadySatisfiedException`
- состояние: `availableBalance=10000`, резерв в статусе `ROLLED_BACK`, в `reservation_rollbacks` одна запись
- след: в `card_notifications` ровно одно уведомление `CardServiceRollbackEvent` по карте, и второе не
  появляется в течение 3 секунд

Ограничение реализации: возврат выполняет Card Management, в Transaction Logger он не передаётся, поэтому
след возврата проверяется по уведомлению, а не по записи у логгера

### SC-005: Отказ публикации в RabbitMQ

Класс: `BrokerFailureE2eTest`. Обычная сборка: PASS. Сборка с дефектами: PASS

Способ создания сбоя: остановка контейнера (`docker stop smp-rabbitmq`) из теста перед покупкой

Шаги:

1. Создать карту: баланс 10 000, лимиты 50 000 и 500 000
2. Остановить RabbitMQ
3. `POST /api/transactions`: сумма 1 500
4. Запустить RabbitMQ и через Awaitility дождаться consumer у очереди `transaction-log`

Проверки:

- ответ: `status=DECLINED`, `responseCode=96`, `rrn` пустой
- состояние: `availableBalance=10000`; в `reservations` одна запись в статусе `ROLLED_BACK`; в
  `reservation_rollbacks` одна запись (резерв создан и откатан)
- след: после восстановления брокера у логгера нет записи по карте на протяжении 5 секунд

## 3. Прогон против сборки с дефектами

2 PASS (SC-001, SC-005), 3 FAIL; во втором прогоне падения те же. Тест останавливается на первом упавшем
звене, поэтому остальные звенья после падения проверены вручную (строки «разбор»)

| Проверка | Сценарий | Звено | Ожидали | Получили |
|---|---|---|---|---|
| `availableBalance` после отказа 51 | SC-002 | состояние | 1000 | -500 |
| резерв после отказа 51 (разбор) | SC-002 | состояние | записей нет | запись 1 500, `RESERVED` |
| `limit_usage` после отказа 51 (разбор) | SC-002 | состояние | daily 0, monthly 0 | daily 1500.00, monthly 1500.00 |
| `limit_usage.daily_amount` после отказа 61 | SC-003 | состояние | 6000 | 11000 |
| запись об отказе 61 у логгера (разбор) | SC-003 | след | запись `DECLINED`, `EXCEEDS_AMOUNT_LIMIT` | записи нет |
| HTTP-статус повторного возврата | SC-004 | ответ | 409 | 200 |
| `availableBalance` после повторного возврата (разбор) | SC-004 | состояние | 10000 | 11500 |
| записи в `reservation_rollbacks` (разбор) | SC-004 | состояние | 1 | 2 |
| уведомления `CardServiceRollbackEvent` (разбор) | SC-004 | след | 1 | 2 |

Найдено четыре дефекта из пяти. После возврата на обычную сборку набор снова прошёл 5 из 5

## 4. Баг-репорты

Все отчёты проверены на сборке `practice-7-bugs`.

### BR-001: Покупка при сумме больше баланса получает отказ 51, но сумма всё равно резервируется на карте

- **Шаги.**
  1. Поднять сборку `practice-7-bugs`, дождаться healthy всех контейнеров
  2. Создать карту `POST /api/cards`: `bin=400000`, `cardholderName=TEST CLIENT`, `currencyCode=643`,
     `initialBalance=1000`, `dailyLimit=50000`, `monthlyLimit=500000`. Ожидание: HTTP 201, `availableBalance=1000`
  3. Отправить `POST /api/transactions`: `mti=0100`, `amount=1500`, `processingCode=000000`, `currencyCode=643`,
     уникальные `stan`, `terminalId`, `merchantId`, `mcc=5411`, `acquirerId=ACQ001`. Ожидание: отказ 51
  4. Запросить `GET /api/cards/{pan}` и записи `reservations` по PAN
- **Ожидалось:** отказ 51, баланс 1 000, резерва нет. В `AuthServiceImpl.authorize` при нехватке средств отказ 51
  возвращается до обновления лимитов и резервирования
- **Получено:** ответ верный (`DECLINED`, `51`), но баланс -500 и в `reservations` есть резерв на 1 500
- **Доказательства** (PAN `4000003513100160`, stan `036308`):
  - ответ Gateway:
    `{"mti":"0100","stan":"036308","rrn":null,"authCode":null,"responseCode":"51","status":"DECLINED","declineReason":"INSUFFICIENT_FUNDS","processingTimeMs":28}`;
  - состояние: `availableBalance=-500`; `reservations`: `rrn=634400000005`, `reservation_amount=1500`,
    `status=RESERVED`; `limit_usage`: `daily_amount=1500.00`, `monthly_amount=1500.00`;
  - след: у логгера одна запись `status=DECLINED`, `declineReason=INSUFFICIENT_FUNDS`, `amount=1500`, `rrn=null`
- **Severity:** Critical: в покупке отказали, а деньги заблокированы. **Priority:** High: бывает при каждом
  отказе 51
- **Связи:** `AuthServiceImpl.authorize` (Authorization), `tz/04-authorization.md`, SC-002
- **Воспроизводимость:** 3 раза из 3 (PAN `4000003513100160`, `4000005307855081`, `4000007688504080`)

### BR-002: Отказ 61 по дневному лимиту увеличивает счётчики использованного лимита

- **Шаги.**
  1. Поднять сборку `practice-7-bugs`
  2. Создать карту: `initialBalance=100000`, `dailyLimit=10000`, `monthlyLimit=100000` (остальные поля как в BR-001)
  3. `POST /api/transactions` на 6 000. Ожидание: `APPROVED`, `limit_usage.daily_amount=6000`
  4. `POST /api/transactions` на 5 000 (6 000 + 5 000 больше дневного лимита). Ожидание: отказ 61
  5. Запросить баланс и `limit_usage` по PAN
- **Ожидалось:** отказ 61, счётчики лимитов остаются 6 000. В `LimitUsageRepository.upsertLimitUsage` счётчики
  увеличиваются, только если сумма укладывается в дневной и месячный лимиты; иначе строка не меняется и
  возвращается отказ 61
- **Получено:** ответ и баланс верные, но `daily_amount` и `monthly_amount` стали 11 000
- **Доказательства** (PAN `4000006783277873`):
  - ответ на первую покупку (stan `101154`): `"rrn":"634400000008","responseCode":"00","status":"APPROVED"`;
  - `limit_usage` после первой покупки: `daily_amount=6000.00`, `monthly_amount=6000.00`;
  - ответ на вторую покупку (stan `166061`):
    `{"mti":"0100","stan":"166061","rrn":null,"authCode":null,"responseCode":"61","status":"DECLINED","declineReason":"EXCEEDS_AMOUNT_LIMIT","processingTimeMs":12}`;
  - `limit_usage` после отказа: `daily_amount=11000.00`, `monthly_amount=11000.00`; `availableBalance=94000`;
    в `reservations` одна запись `634400000008` на 6 000
- **Severity:** Major: деньги не списываются, но отклонённая попытка съедает лимит, и до конца дня клиенту
  будут отказывать. **Priority:** High: бывает при каждом отказе 61
- **Связи:** `LimitUsageRepository.upsertLimitUsage` (Authorization), `tz/04-authorization.md`, SC-003
- **Воспроизводимость:** 3 раза из 3 (PAN `4000006783277873`, `4000005214520661`, `4000003435128588`)

### BR-003: Повторный возврат по тому же rrn принимается и возвращает деньги второй раз

- **Шаги.**
  1. Поднять сборку `practice-7-bugs`
  2. Создать карту: `initialBalance=10000`, `dailyLimit=50000`, `monthlyLimit=500000`
  3. `POST /api/transactions` на 1 500. Ожидание: `APPROVED`, баланс 8 500, запомнить `rrn`
  4. `POST /api/cards/{pan}/rollback` с телом `{"rrn": <rrn>, "pan": <pan>, "amount": 1500}`. Ожидание: HTTP 200, баланс 10 000
  5. Повторить запрос шага 4 без изменений. Ожидание: HTTP 409, баланс не меняется
  6. Запросить баланс, `reservation_rollbacks` и `card_notifications` по PAN
- **Ожидалось:** повтор отклонён с HTTP 409, баланс 10 000. Так описан контракт rollback (ответ 409 в
  `CardController`), так же работает обычная сборка
- **Получено:** повтор принят (HTTP 200), баланс 11 500, в `reservation_rollbacks` две записи на один резерв,
  уведомлений о возврате два
- **Доказательства** (PAN `4000004548830029`, stan `172771`, rrn `634400000011`):
  - ответ на покупку: `"rrn":"634400000011","authCode":"PA9G52","responseCode":"00","status":"APPROVED"`, баланс 8 500;
  - первый возврат: HTTP 200, `"availableBalance":10000`;
  - повторный возврат: HTTP 200, `"availableBalance":11500`;
  - состояние: резерв `634400000011` в статусе `ROLLED_BACK`; в `reservation_rollbacks` две записи на 1 500 с
    одинаковым `reservation_id` (в `flyway_schema_history` есть миграция `5.9 drop uk reservation rollbacks`);
  - след: `card_notifications` по PAN: `CardServiceReserveEvent` x1, `CardServiceRollbackEvent` x2
- **Severity:** Critical: клиенту начисляются лишние деньги. **Priority:** High: прямой убыток
- **Связи:** контракт `POST /api/cards/{pan}/rollback`, SC-004
- **Воспроизводимость:** 3 раза из 3 (PAN `4000004548830029`, `4000007892118685`, `4000001955104195`)

### BR-004: Отказ 61 по лимиту не записывается в Transaction Logger

- **Шаги.** Шаги 1-4 из BR-002, затем `GET /api/transactions/search?pan={pan}` через Gateway через 3 секунды
  и повторно через несколько минут
- **Ожидалось:** у логгера две записи: `APPROVED` на 6 000 и `DECLINED` на 5 000. В `RouteService.route` (Switch)
  транзакция публикуется в очередь логгера при любом статусе ответа. Отказ 51 на этой же сборке в логгер попадает
- **Получено:** у логгера только `APPROVED`, записи об отказе нет и через несколько минут. Очередь и DLQ пусты
- **Доказательства** (PAN `4000006783277873`, stan отказа `166061`):
  - ответ на отказ: `"stan":"166061","responseCode":"61","status":"DECLINED","declineReason":"EXCEEDS_AMOUNT_LIMIT"`;
  - логгер: `{"total":1,"transactions":[{"stan":"101154","rrn":"634400000008","status":"APPROVED","amount":6000,...}]}`;
  - в таблице `transactions` нет ни одной записи с `EXCEEDS_AMOUNT_LIMIT`;
  - лог Switch: для одобрений и отказа 51 есть строка `Published TX <stan> to queue`, для отказов 61 (stan
    `166061`, `264954`) её нет
- **Severity:** Major: отказы по лимиту пропадают из журнала, деньги не затронуты. **Priority:** Medium
- **Связи:** `RouteService.route` (Switch), `tz/03-switch.md`, SC-003 (тест падает раньше на BR-002, этот
  дефект найден при разборе)
- **Воспроизводимость:** 3 раза из 3 (те же карты, что в BR-002)

## 5. Что осталось непроверенным

- Пятый дефект не найден. Не проверялись отказы 14, 54 и 05, месячный лимит и остальные типы уведомлений
- Из технических сценариев есть только отказ публикации; DLQ, недоступность Bin Lookup и Card Management нет
- Параллельные операции по одной карте
- Освобождение лимита при возврате: на обычной сборке возврат `limit_usage` не уменьшает, в набор это не вошло
