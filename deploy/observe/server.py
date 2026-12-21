"""Tokenless bridge. Only the runner's loopback port-forward may replace discovery data."""
from collections import deque
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
from threading import Thread
import time


snapshot = {}
alerts = deque(maxlen=128)


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def respond(self, value, mime='application/json'):
        data = (json.dumps(value) if mime == 'application/json' else value).encode()
        self.send_response(200)
        self.send_header('Content-Type', mime)
        self.send_header('Content-Length', str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        view = snapshot
        if self.path == '/alerts' and self.server.server_port == 8001:
            return self.respond(list(alerts))
        if time.monotonic() > view.get('expires', 0):
            view = {}
        if self.path == '/targets':
            return self.respond(view.get('targets', []))
        if self.path == '/metrics':
            return self.respond(view.get('metrics', ''), 'text/plain; version=0.0.4')
        self.send_error(404)

    def do_POST(self):
        global snapshot
        length = int(self.headers.get('Content-Length', 0))
        if not 0 < length <= 65536:
            return self.send_error(413)
        payload = json.loads(self.rfile.read(length))
        if self.path == '/refresh' and self.server.server_port == 8001:
            snapshot = dict(payload, expires=time.monotonic() + 20)
        elif self.path == '/alerts' and self.server.server_port == 8000:
            for alert in payload['alerts']:
                alerts.append(dict(received_ms=time.time_ns() // 1000000, name=alert['labels']['alertname'],
                                   status=alert['status'], fingerprint=alert['fingerprint'],
                                   start=alert['startsAt'], end=alert['endsAt']))
        else:
            return self.send_error(404)
        self.respond({})


if __name__ == '__main__':
    control = HTTPServer(('127.0.0.1', 8001), Handler)
    Thread(target=control.serve_forever, daemon=True).start()
    HTTPServer(('', 8000), Handler).serve_forever()
