#!/usr/bin/env python3
"""A stand-in for ntfy for the private test server of run.sh, loopback only: POST /<topic> queues a message and
GET /<topic>/poll takes the oldest one (204 when there is none)."""
import collections
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

queues = collections.defaultdict(collections.deque)


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def reply(self, code, body=b""):
        self.send_response(code)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        topic = self.path.partition("?")[0].strip("/")
        body = self.rfile.read(int(self.headers.get("Content-Length") or 0))
        queues[topic].append(body)
        print(topic, body[:200], flush=True)
        self.reply(200)

    def do_GET(self):
        topic, _, verb = self.path.strip("/").partition("/")
        if verb != "poll":
            return self.reply(404)
        try:
            self.reply(200, queues[topic].popleft())
        except IndexError:
            self.reply(204)


if __name__ == "__main__":
    ThreadingHTTPServer(("127.0.0.1", int(sys.argv[1])), Handler).serve_forever()
