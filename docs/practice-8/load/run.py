import csv
import json
import threading
import time
import urllib.parse
import urllib.request

GATEWAY = "http://gateway:8080"
TERMINAL = "http://terminal-simulator:8080/api/simulator/terminal"
LOGGER = "http://transaction-logger:8080"
PROMETHEUS = "http://prometheus:9090"
DATA = "/load/data"

CARDS = 50
TPS = 5
WARMUP_S = 90
MEASURE_S = 305
CARD = {"bin": "400000", "cardholderName": "LOAD TEST", "currencyCode": "643",
        "initialBalance": 1_000_000_000, "dailyLimit": 1_000_000_000, "monthlyLimit": 2_000_000_000}

PURCHASES = 'job="gateway",method="POST",status="200",uri="UNKNOWN"'
RANGE_QUERIES = {
    "up": "up",
    "gateway_tps": f"sum(rate(http_server_requests_seconds_count{{{PURCHASES}}}[1m]))",
    "gateway_p95_ms": "histogram_quantile(0.95, sum by (le) "
                      f"(rate(http_server_requests_seconds_bucket{{{PURCHASES}}}[1m]))) * 1000",
    "cpu_percent": "100 * process_cpu_usage",
    "hikari_active": "hikaricp_connections_active",
    "hikari_pending": "hikaricp_connections_pending",
    "hikari_max": "hikaricp_connections_max",
    "queue_ready": "rabbitmq_queue_messages_ready",
    "queue_unacked": "rabbitmq_queue_messages_unacked",
}


def call(url, body=None):
    data = None if body is None else json.dumps(body).encode()
    request = urllib.request.Request(url, data, {"Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=60) as response:
        text = response.read()
    return json.loads(text) if text else None


def prometheus(path, **params):
    return call(f"{PROMETHEUS}/api/v1/{path}?{urllib.parse.urlencode(params)}")["data"]["result"]


def journal_total():
    return call(f"{LOGGER}/api/transactions/search?limit=1")["total"]


def meter_rows():
    with open(f"{DATA}/meter.csv", encoding="utf-8") as file:
        return sum(1 for _ in file) - 1


def watch_journal(stop, rows):
    while not stop.wait(5):
        answered = meter_rows()
        rows.append([f"{time.time():.3f}", answered, journal_total()])


def save_csv(name, header, rows):
    with open(f"{DATA}/{name}", "w", newline="", encoding="utf-8") as file:
        writer = csv.writer(file, lineterminator="\n")
        writer.writerow(header)
        writer.writerows(rows)


assert meter_rows() == 0 and journal_total() == 0, "Стенд не пустой, нужен down -v и новый запуск"
card_numbers = {}
for number in range(1, CARDS + 1):
    card = call(f"{GATEWAY}/api/cards", CARD)
    assert card["status"] == "ACTIVE" and card["availableBalance"] == CARD["initialBalance"], card
    card_numbers[card["pan"]] = number

lag_rows, stop_watch = [], threading.Event()
watcher = threading.Thread(target=watch_journal, args=(stop_watch, lag_rows))
call(f"{TERMINAL}/start-continuous", {"tps": TPS, "transactionType": "NORMAL"})
try:
    watcher.start()
    time.sleep(10)
    assert meter_rows() > 0, "Покупки не доходят до измерителя, смотрите логи терминала"
    time.sleep(WARMUP_S - 10)
    start = time.time()
    print("Измерение началось", flush=True)
    time.sleep(MEASURE_S)
finally:
    end = time.time()
    call(f"{TERMINAL}/stop", {})
    stop_watch.set()
stopped = time.time()

while journal_total() < meter_rows() and time.time() < stopped + 60:
    time.sleep(0.1)
drained = time.time()
watcher.join()

rows, offset = [], 0
while True:
    page = call(f"{GATEWAY}/api/transactions/search?limit=500&offset={offset}")
    rows += [[t["terminalId"], t["stan"], t["rrn"], t["status"], t["amount"], card_numbers[t["pan"]]]
             for t in page["transactions"]]
    offset += 500
    if offset >= page["total"]:
        break
save_csv("journal.csv", ["terminal_id", "stan", "rrn", "status", "amount", "card_number"], rows)
save_csv("journal-lag.csv", ["at", "answered", "in_journal"], lag_rows)

time.sleep(20)
snapshot = {name: prometheus("query_range", query=query, start=start, end=end, step=15)
            for name, query in RANGE_QUERIES.items()}
window = f"[{int(end - start)}s]"
snapshot["raw_buckets"] = prometheus(
    "query", query=f"http_server_requests_seconds_bucket{{{PURCHASES}}}{window}", time=end)
snapshot["minutes"] = [
    {"end": start + 60 * minute,
     **{name: prometheus("query", query=RANGE_QUERIES[name], time=start + 60 * minute)
        for name in ("gateway_tps", "gateway_p95_ms")}}
    for minute in range(1, MEASURE_S // 60 + 1)]
with open(f"{DATA}/prometheus.json", "w", encoding="utf-8") as file:
    json.dump(snapshot, file, indent=1)
    file.write("\n")
with open(f"{DATA}/run.json", "w", encoding="utf-8") as file:
    json.dump({"tps": TPS, "cards": CARDS, "card": CARD, "warmup_s": WARMUP_S, "start": start, "end": end,
               "stopped": stopped, "journal_complete": drained}, file, indent=1)
    file.write("\n")
print("Готово, данные в docs/practice-8/load/data", flush=True)
