#!/usr/bin/env python3
"""W6 e2e 用的零依赖 OpenAI 兼容 mock LLM（stdlib HTTPServer）。

- 模型名包含 "slow" 时先 sleep（默认 10s，E2E_SLOW_SECONDS 可调），用于 SIGTERM drain 在途 run；
- 模型名包含 "slowtool" 时先 sleep 再返回工具调用（T15 僵尸冻结在工具调用前）；
- 模型名包含 "tool" 时返回对 MCP slow_sleep 的工具调用（"toolfast" 秒数 0，
  其他含 tool 模型默认 12s，E2E_TOOL_CALL_SECONDS 可调），收到 role=tool
  结果后返回最终文本（多段 delta + tool_call 交错，T3/T20 用）；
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
        messages = body.get("messages") or []
        has_tool_result = any(
            isinstance(m, dict) and m.get("role") == "tool" for m in messages)
        model_lower = model.lower()
        if "slow" in model_lower:
            time.sleep(float(os.environ.get("E2E_SLOW_SECONDS", "10")))
        reply = REPLY
        tool_call = None
        if "tool" in model_lower and not has_tool_result:
            if "toolfast" in model_lower:
                seconds = 0.0
            else:
                seconds = float(os.environ.get("E2E_TOOL_CALL_SECONDS", "12"))
            args = json.dumps({"seconds": seconds}, separators=(",", ":"))
            tool_call = {
                "id": "call_slow_sleep_1",
                "type": "function",
                "function": {"name": "slow_sleep", "arguments": args},
            }
            reply = ""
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

            if tool_call is not None:
                chunk({"role": "assistant", "content": "先调用工具。"})
                chunk({"tool_calls": [{
                    "index": 0,
                    "id": tool_call["id"],
                    "type": "function",
                    "function": tool_call["function"],
                }]})
                chunk({}, "tool_calls")
                self.wfile.write(b"data: [DONE]\n\n")
                self.wfile.flush()
                return
            if has_tool_result and "tool" in model_lower:
                chunk({"role": "assistant", "content": "工具调用完成。"})
                chunk({"content": "已完成总结。"})
                chunk({}, "stop")
                self.wfile.write(b"data: [DONE]\n\n")
                self.wfile.flush()
                return
            chunk({"role": "assistant", "content": reply[:6]})
            chunk({"content": reply[6:]})
            chunk({}, "stop")
            self.wfile.write(b"data: [DONE]\n\n")
            self.wfile.flush()
            return
        if tool_call is not None:
            self._json({
                "id": cid,
                "object": "chat.completion",
                "created": created,
                "model": model,
                "choices": [{
                    "index": 0,
                    "message": {"role": "assistant", "content": "先调用工具。",
                                "tool_calls": [tool_call]},
                    "finish_reason": "tool_calls",
                }],
                "usage": {"prompt_tokens": 12, "completion_tokens": 8, "total_tokens": 20},
            })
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
    host = os.environ.get("E2E_MOCK_BIND", "127.0.0.1")
    ThreadingHTTPServer((host, port), Handler).serve_forever()


if __name__ == "__main__":
    main()
