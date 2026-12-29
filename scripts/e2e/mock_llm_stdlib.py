#!/usr/bin/env python3
"""W6 e2e 用的零依赖 OpenAI 兼容 mock LLM（stdlib HTTPServer）。

- 模型名包含 "slow" 时先 sleep（默认 10s，E2E_SLOW_SECONDS 可调），用于 SIGTERM drain 在途 run；
- 支持 stream=true 的 SSE 分块与非流式 JSON；返回固定文案与 usage。
用法：python3 scripts/e2e/mock_llm_stdlib.py [port]（默认 19999）
"""
from __future__ import annotations

import json
import os
import sys
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

REPLY = "这是 W6 e2e mock 回复：用于验证 run 协议与 worker drain。"


class Handler(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass

    def _json(self, obj, status=200):
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path.startswith("/health"):
            self._json({"status": "ok"})
        else:
            self._json({"data": []})

    def do_POST(self):
        length = int(self.headers.get("Content-Length", "0"))
        raw = self.rfile.read(length) if length else b"{}"
        try:
            body = json.loads(raw or b"{}")
        except Exception:
            body = {}
        model = str(body.get("model") or "mock")
        if "slow" in model.lower():
            time.sleep(float(os.environ.get("E2E_SLOW_SECONDS", "10")))
        reply = REPLY
        cid = f"chatcmpl-{int(time.time() * 1000)}"
        created = int(time.time())
        if body.get("stream"):
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.send_header("Cache-Control", "no-cache")
            self.end_headers()

            def chunk(delta, finish=None):
                payload = {
                    "id": cid,
                    "object": "chat.completion.chunk",
                    "created": created,
                    "model": model,
                    "choices": [{"index": 0, "delta": delta, "finish_reason": finish}],
                }
                self.wfile.write(
                    ("data: " + json.dumps(payload, ensure_ascii=False) + "\n\n").encode("utf-8"))
                self.wfile.flush()

            chunk({"role": "assistant", "content": reply[:6]})
            chunk({"content": reply[6:]})
            chunk({}, "stop")
            self.wfile.write(b"data: [DONE]\n\n")
            self.wfile.flush()
            return
        self._json({
            "id": cid,
            "object": "chat.completion",
            "created": created,
            "model": model,
            "choices": [{
                "index": 0,
                "message": {"role": "assistant", "content": reply},
                "finish_reason": "stop",
            }],
            "usage": {"prompt_tokens": 12, "completion_tokens": 8, "total_tokens": 20},
        })


def main() -> None:
    port = int(sys.argv[1]) if len(sys.argv) > 1 else int(os.environ.get("E2E_MOCK_PORT", "19999"))
    ThreadingHTTPServer(("127.0.0.1", port), Handler).serve_forever()


if __name__ == "__main__":
    main()
