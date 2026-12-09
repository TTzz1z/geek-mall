"""Single-purpose checkout delay proxy and deterministic OpenAI-compatible SSE fixture."""
import argparse
import http.client
import json
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

SNAPSHOTS = "/api/v1/internal/products/sku-snapshots"


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *_):
        # Request URLs, headers and bodies may carry credentials.
        pass

    def send_bytes(self, status, body, content_type):
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def send_json(self, value, status=200):
        self.send_bytes(status, json.dumps(value).encode(), "application/json")

    def read_body(self):
        size = int(self.headers.get("Content-Length", "0"))
        if not 0 <= size <= 1024 * 1024:
            raise ValueError("invalid body length")
        return self.rfile.read(size)

    def do_GET(self):
        if self.server.mode == "checkout" and self.path == "/state":
            with self.server.lock:
                state = self.server.state.copy()
            self.send_json(state)
        elif self.server.mode == "checkout" and self.path == "/metrics":
            self.forward("trade", 9005, "GET", "/actuator/prometheus")
        else:
            self.send_error(404)

    def do_POST(self):
        try:
            body = self.read_body()
            if self.server.mode == "model":
                if self.path == "/v1/chat/completions":
                    self.model(json.loads(body))
                else:
                    self.send_error(404)
            elif self.path == "/config":
                config = json.loads(body)
                delay = config.get("delayMs")
                barrier = config.get("barrier", False)
                if type(delay) is not int or delay not in (0, 400) or type(barrier) is not bool:
                    self.send_error(400)
                    return
                with self.server.lock:
                    self.server.release.set()
                    self.server.release = threading.Event()
                    self.server.state.update(delayMs=delay, barrierArmed=barrier, snapshotRequests=0)
                self.send_json({"delayMs": delay, "barrierArmed": barrier})
            elif self.path == "/release":
                with self.server.lock:
                    self.server.release.set()
                self.send_json({"released": True})
            elif self.path == SNAPSHOTS:
                self.forward("merchant-product", 9002, "POST", SNAPSHOTS, body)
            else:
                self.send_error(404)
        except (ValueError, TypeError, AttributeError):
            self.send_error(400)

    def forward(self, host, port, method, path, body=None):
        upstream = http.client.HTTPConnection(host, port, timeout=10)
        try:
            allowed = ("Content-Type", "X-Internal-Key", "traceparent", "tracestate", "X-Request-ID")
            headers = {key: self.headers[key] for key in allowed if key in self.headers}
            upstream.request(method, path, body, headers)
            response = upstream.getresponse()
            data = response.read()
            content_type = response.getheader("Content-Type", "application/octet-stream")
        except (OSError, http.client.HTTPException):
            self.send_error(502)
            return
        finally:
            upstream.close()

        if path == SNAPSHOTS:
            with self.server.lock:
                state = self.server.state
                state["snapshotRequests"] += 1
                delay_seconds = state["delayMs"] / 1000
                release = self.server.release if state["barrierArmed"] and response.status == 200 else None
                if release:
                    state["barrierArmed"] = False
                    state["barrierWaiting"] = True
            if release:
                try:
                    if not release.wait(10):
                        self.send_error(504)
                        return
                finally:
                    with self.server.lock:
                        self.server.state["barrierWaiting"] = False
            time.sleep(delay_seconds)
        self.send_bytes(response.status, data, content_type)

    def model(self, request):
        if request.get("stream") is not True or request.get("model") != "benchmark-fixture":
            self.send_error(400)
            return
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream; charset=utf-8")
        self.end_headers()
        # A grounded, fixed response for SKU 11001 in the seeded catalog.
        for text in ("NovaBook Pro 14：6999元。", "价格以商品页为准。"):
            time.sleep(0.05)
            chunk = {"model": "benchmark-fixture", "choices": [{"index": 0, "delta": {"content": text}}]}
            self.wfile.write(("data: " + json.dumps(chunk, ensure_ascii=False) + "\n\n").encode())
            self.wfile.flush()
        final = {"choices": [{"index": 0, "delta": {}, "finish_reason": "stop"}],
                 "usage": {"prompt_tokens": 64, "completion_tokens": 16, "total_tokens": 80}}
        self.wfile.write(("data: " + json.dumps(final) + "\n\ndata: [DONE]\n\n").encode())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("checkout", "model"))
    args = parser.parse_args()
    server = ThreadingHTTPServer(("0.0.0.0", 8081), Handler)
    server.mode = args.mode
    server.lock = threading.Lock()
    server.release = threading.Event()
    server.state = {"delayMs": 0, "barrierArmed": False, "barrierWaiting": False, "snapshotRequests": 0}
    server.serve_forever()
