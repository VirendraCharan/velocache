"""Scheduling-only receiver. No application or database dependencies."""
import json
import os
import secrets
import signal
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


def token():
    # Opaque, local to this process. setup() expects exactly three dot-separated parts.
    return "synthetic." + secrets.token_hex(24) + ".local"


def respond(method, path, headers, tenants, tokens, dev):
    if method == "POST" and headers.get("X-Dev-Secret") == dev:
        for i, tenant in enumerate(tenants):
            if path == "/api/dev/token?tenantId=" + tenant:
                return "token", i, 200, tokens[i]
    if method == "GET" and path == "/api/data?endpoint=/api/data":
        for i, value in enumerate(tokens):
            if headers.get("Authorization") == "Bearer " + value:
                return "data", i, 200, "origin-data-for-" + tenants[i] + "/api/data"
    return "unexpected", -1, 403, "rejected"


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass  # Never log request lines, headers or bodies.

    def parse_request(self):
        received = time.time_ns() // 1_000_000
        if not super().parse_request():
            self.server.record("unexpected", -1, 400, received)
            return False
        kind, tenant, status, body = respond(self.command, self.path, self.headers,
                                             self.server.tenants, self.server.tokens, self.server.dev)
        self.server.record(kind, tenant, status, received)
        payload = body.encode("ascii")
        self.send_response(status)
        self.send_header("Content-Type", "text/plain")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)
        return False  # Response already sent, including for unknown methods.


class Receiver(ThreadingHTTPServer):
    daemon_threads = False
    timeout = 0.25

    def record(self, kind, tenant, status, received):
        with self.lock:
            self.seq += 1
            self.ledger.write(json.dumps(dict(seq=self.seq, kind=kind, tenant=tenant,
                                              status=status, received=received)) + "\n")
            self.ledger.flush()

    def handle_error(self, request, client_address):
        self.failed = True


def main():
    tenants = os.environ["VC_TENANTS"].split(",")
    dev = os.environ["VC_DEV"]
    if not dev or len(set(tenants)) != 3 or len(tenants) != 3 or not all(tenants):
        raise ValueError("invalid synthetic identity")
    stop = threading.Event()
    signal.signal(signal.SIGTERM, lambda *_: stop.set())
    with open("/out/ledger.ndjson", "x", encoding="utf8") as ledger, Receiver(("", 8080), Handler) as server:
        server.tenants, server.tokens, server.dev = tenants, [token() for _ in tenants], dev
        server.lock, server.seq, server.ledger, server.failed = threading.Lock(), 0, ledger, False
        while not stop.is_set() and not server.failed:
            server.handle_request()
    if server.failed:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
