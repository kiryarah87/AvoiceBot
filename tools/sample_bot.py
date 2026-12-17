#!/usr/bin/env python3
"""Local voiceBot stub: POST /v1/messages, then GET /v1/messages/<id>."""

import argparse
import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SAMPLE_PATH = ROOT / "app" / "src" / "main" / "assets" / "sample-reply.json"
PENDING = {}
POLLS = {}


class Handler(BaseHTTPRequestHandler):
    token = ""

    def do_POST(self):
        if self.path.rstrip("/") != "/v1/messages":
            self._send(404, {"id": "", "status": "error", "error": "not found"})
            return
        if not self._authorized():
            return
        length = int(self.headers.get("Content-Length", "0"))
        raw = self.rfile.read(length)
        message = json.loads(raw.decode("utf-8") or "{}")
        message_id = message.get("id") or "missing-id"
        reply = json.loads(SAMPLE_PATH.read_text(encoding="utf-8"))
        reply["id"] = message_id
        PENDING[message_id] = reply
        print(f"POST {message_id} text={message.get('text')!r}", flush=True)
        self._send(202, {"id": message_id, "status": "pending"})

    def do_GET(self):
        prefix = "/v1/messages/"
        if not self.path.startswith(prefix):
            self._send(404, {"id": "", "status": "error", "error": "not found"})
            return
        if not self._authorized():
            return
        message_id = self.path[len(prefix):].split("?", 1)[0]
        reply = PENDING.get(message_id)
        if reply is None:
            print(f"GET {message_id} pending", flush=True)
            self._send(200, {"id": message_id, "status": "pending"})
            return
        seen = POLLS.get(message_id, 0) + 1
        POLLS[message_id] = seen
        if seen == 1:
            print(f"GET {message_id} pending text", flush=True)
            self._send(
                200,
                {
                    "id": message_id,
                    "status": "pending",
                    "text": "Вспоминаю название…",
                    "progress": "recall",
                },
            )
            return
        print(f"GET {message_id} done cards={len(reply.get('cards', []))}", flush=True)
        self._send(200, reply)

    def _authorized(self):
        if not self.token:
            return True
        header = self.headers.get("Authorization", "")
        if header == f"Bearer {self.token}":
            return True
        self._send(401, {"id": "", "status": "error", "error": "unauthorized"})
        return False

    def _send(self, code, payload):
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, fmt, *args):
        return


def main():
    parser = argparse.ArgumentParser(description="Local voiceBot HTTP stub")
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=8787)
    parser.add_argument("--token", default="", help="Optional Bearer token. Empty means no check.")
    args = parser.parse_args()
    Handler.token = args.token
    server = ThreadingHTTPServer((args.host, args.port), Handler)
    print(f"voiceBot stub on http://{args.host}:{args.port}", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
