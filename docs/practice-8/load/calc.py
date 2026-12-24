import csv
import json
import math
from collections import Counter, defaultdict
from datetime import datetime, timedelta, timezone
from pathlib import Path

DATA = Path(__file__).parent / "data"
MSK = timezone(timedelta(hours=3))


def read_csv(name):
    with open(DATA / name, encoding="utf-8") as file:
        return list(csv.DictReader(file))


def p95(values):
    return sorted(values)[math.ceil(0.95 * len(values)) - 1]


def clock(timestamp):
    return datetime.fromtimestamp(timestamp, MSK).strftime("%d.%m.%Y %H:%M:%S.%f")[:-3]


run = json.loads((DATA / "run.json").read_text(encoding="utf-8"))
prom = json.loads((DATA / "prometheus.json").read_text(encoding="utf-8"))
start, end = run["start"], run["end"]
rows = read_csv("meter.csv")
for row in rows:
    row["sent_at"], row["duration_ms"] = float(row["sent_at"]), float(row["duration_ms"])
warmup = [row for row in rows if row["sent_at"] < start]
window = [row for row in rows if start <= row["sent_at"] < end]

print("Окно измерения")
print(clock(start), "-", clock(end), f"= {end - start:.3f} с")
print("прогрев:", len(warmup), "| измерение:", len(window), "| после окна:", len(rows) - len(warmup) - len(window))

print("Клиент")
durations = [row["duration_ms"] for row in window]
errors = [row for row in window if (row["http_status"], row["response_code"]) != ("200", "00")]
stans = sorted(row["stan"] for row in window)
print(f"p95 {p95(durations):.1f} мс, максимум {max(durations):.1f} мс")
print(f"ошибок {len(errors)} из {len(window)} = {100 * len(errors) / len(window):.2f}%")
print(f"TPS {len(window) / (end - start):.3f}, отклонение {100 * (len(window) / (end - start) / run['tps'] - 1):.2f}%")
print("терминалы:", {row["terminal_id"] for row in rows}, "| STAN:", stans[0], "-", stans[-1],
      "| уникальных пар терминал + STAN:", len({(row["terminal_id"], row["stan"]) for row in window}))

print("Сервер, Prometheus")
buckets, first, last = {}, None, None
for series in prom["raw_buckets"]:
    first, last = series["values"][0], series["values"][-1]
    buckets[float(series["metric"]["le"].replace("+Inf", "inf"))] = float(last[1]) - float(first[1])
total, target, lower, below = buckets[math.inf], 0.95 * buckets[math.inf], 0.0, 0.0
for bound in sorted(buckets):
    if buckets[bound] >= target:
        break
    lower, below = bound, buckets[bound]
print(f"p95 {1000 * (lower + (bound - lower) * (target - below) / (buckets[bound] - below)):.1f} мс "
      f"по {total:.0f} ответам за {last[0] - first[0]:.0f} с, TPS {total / (last[0] - first[0]):.3f}")

print("По минутам: запросы | TPS клиента | TPS Gateway | p95 клиента | p95 Gateway")
for number, minute in enumerate(prom["minutes"]):
    left, right = start + 60 * number, start + 60 * (number + 1)
    part = [row["duration_ms"] for row in window if left <= row["sent_at"] < right]
    server = [float(minute[name][0]["value"][1]) for name in ("gateway_tps", "gateway_p95_ms")]
    print(f"{60 * number}-{60 * (number + 1)} с | {len(part)} | {len(part) / 60:.3f} | {server[0]:.3f}"
          f" | {p95(part):.1f} | {server[1]:.1f}")

print("Журнал")
journal = read_csv("journal.csv")
keys = Counter((row["terminal_id"], row["stan"], row["rrn"], row["status"]) for row in journal)
found = [keys[(row["terminal_id"], row["stan"], row["rrn"], "APPROVED")] for row in rows]
print(f"записей {len(journal)}, найдены ровно один раз {found.count(1)} из {len(rows)} ответов")
print(f"журнал полон через {run['journal_complete'] - run['stopped']:.3f} с после остановки")
lag = [(int(row["answered"]) - int(row["in_journal"])) for row in read_csv("journal-lag.csv")
       if start <= float(row["at"]) < end]
print(f"отставание журнала: {len(lag)} замеров, минимум {min(lag)}, максимум {max(lag)}, последний {lag[-1]}")

print("Карты")
spent = defaultdict(float)
for row in journal:
    spent[row["card_number"]] += float(row["amount"])
print(f"использовано {len(spent)}, максимум по карте {max(spent.values()):.0f}, "
      f"запас {run['card']['initialBalance'] / max(spent.values()):.1f}")

print("Ресурсы, максимум по снимкам")
for name in ("up", "cpu_percent", "hikari_active", "hikari_pending", "hikari_max", "queue_ready", "queue_unacked"):
    for series in prom[name]:
        labels = series["metric"]
        values = [float(value) for _, value in series["values"]]
        label = labels.get("queue") or labels.get("job")
        print(f"{name} {label}: максимум {max(values):.2f}, минимум {min(values):.2f}, снимков {len(values)}")
