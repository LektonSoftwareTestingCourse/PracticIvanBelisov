import csv
import http.client
import json
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

FIELDS = ["sent_at", "duration_ms", "http_status", "response_code", "terminal_id", "stan", "rrn"]
lock = threading.Lock()
out = open("/load/data/meter.csv", "w", newline="", encoding="utf-8")
writer = csv.writer(out, lineterminator="\n")
writer.writerow(FIELDS)
out.flush()


class Meter(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def reply(self, status, body):
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def read_body(self):
        if self.headers.get("Transfer-Encoding") != "chunked":
            return self.rfile.read(int(self.headers["Content-Length"]))
        body = b""
        while size := int(self.rfile.readline(), 16):
            body += self.rfile.read(size)
            self.rfile.readline()
        self.rfile.readline()
        return body

    def do_GET(self):
        self.reply(200, b'{"status":"ok"}')

    def do_POST(self):
        body = self.read_body()
        request = json.loads(body)
        sent_at = time.time()
        started = time.perf_counter()
        try:
            gateway = http.client.HTTPConnection("gateway", 8080, timeout=30)
            gateway.request("POST", self.path, body, {"Content-Type": "application/json"})
            response = gateway.getresponse()
            status, answer = response.status, response.read()
            gateway.close()
        except OSError as error:
            status, answer = 502, json.dumps({"error": str(error)}).encode()
        duration_ms = (time.perf_counter() - started) * 1000
        try:
            parsed = json.loads(answer)
        except ValueError:
            parsed = {}
        with lock:
            writer.writerow([f"{sent_at:.6f}", f"{duration_ms:.3f}", status, parsed.get("responseCode"),
                             request.get("terminalId"), request.get("stan"), parsed.get("rrn")])
            out.flush()
        self.reply(status, answer)

    def log_message(self, *args):
        pass


class Server(ThreadingHTTPServer):
    daemon_threads = True
    request_queue_size = 128


Server(("", 8080), Meter).serve_forever()
