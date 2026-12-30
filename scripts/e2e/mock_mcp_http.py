#!/usr/bin/env python3
"""零依赖 MCP streamable_http mock：提供 sleep 工具（slow_sleep）与 start/end/abort 计数。

用法：python3 scripts/e2e/mock_mcp_http.py [port] [count-file]
- POST /mcp JSON-RPC（initialize 返回 Mcp-Session-Id，tools/list，tools/call）；
- DELETE /mcp 取消该会话在途工具（sleep 分段等待 cancel 事件，记 abort 不记 end）；
- 绑定地址由 E2E_MCP_BIND 控制（默认 127.0.0.1；容器访问宿主时设 0.0.0.0）。
"""
from __future__ import annotations

import json
import os
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

LOCK = threading.Lock()
SESSIONS: dict[str, dict] = {}
COUNTER = [0]
COUNT_FILE = ""


def record(event: str, args: dict, sid: str | None) -> None:
    if not COUNT_FILE:
        return
    try:
        with LOCK:
            with open(COUNT_FILE, "a", encoding="utf-8") as fh:
                fh.write(json.dumps({
                    "event": event,
                    "tool": "sleep",
                    "args": args,
                    "pid": os.getpid(),
                    "sid": sid,
                    "ts": time.time(),
                }, ensure_ascii=False) + "\n")
    except OSError:
        pass


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt: str, *args: object) -> None:
        pass

    def _send(self, obj: dict | None, status: int = 200, headers: dict | None = None) -> None:
        body = b"" if obj is None else json.dumps(obj, ensure_ascii=False).encode("utf-8")
        try:
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            for key, value in (headers or {}).items():
                self.send_header(key, value)
            self.end_headers()
            if body:
                self.wfile.write(body)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def _session(self) -> tuple[str | None, dict | None]:
        sid = self.headers.get("Mcp-Session-Id")
        if not sid:
            return None, None
        with LOCK:
            return sid, SESSIONS.get(sid)

    def do_GET(self) -> None:
        if self.path.startswith("/health"):
            self._send({"status": "ok"})
        else:
            self._send({"error": "not found"}, 404)

    def do_DELETE(self) -> None:
        sid, sess = self._session()
        if sid:
            with LOCK:
                sess = SESSIONS.pop(sid, sess)
            if sess is not None:
                sess["cancel"].set()
        self._send(None, 200)

    def do_POST(self) -> None:
        length = int(self.headers.get("Content-Length", "0"))
        raw = self.rfile.read(length) if length else b"{}"
        try:
            req = json.loads(raw or b"{}")
        except Exception:
            self._send({"jsonrpc": "2.0", "id": None, "error": {"code": -32700, "message": "parse error"}}, 400)
            return
        method = req.get("method")
        rid = req.get("id")
        if method == "initialize":
            with LOCK:
                COUNTER[0] += 1
                sid = f"mock-session-{COUNTER[0]}"
                SESSIONS[sid] = {"cancel": threading.Event()}
            self._send({"jsonrpc": "2.0", "id": rid, "result": {
                "protocolVersion": "2024-11-05",
                "capabilities": {"tools": {}},
                "serverInfo": {"name": "mock-slow-http", "version": "1.0"},
            }}, 200, {"Mcp-Session-Id": sid})
            return
        if rid is None:
            self._send(None, 202)
            return
        if method == "tools/list":
            self._send({"jsonrpc": "2.0", "id": rid, "result": {"tools": [{
                "name": "sleep",
                "description": "Mock long-running tool: sleep for the requested seconds.",
                "inputSchema": {
                    "type": "object",
                    "properties": {"seconds": {"type": "number"}},
                    "required": ["seconds"],
                },
            }]}})
            return
        if method == "tools/call":
            params = req.get("params") or {}
            args = params.get("arguments") or {}
            try:
                seconds = max(0.0, float(args.get("seconds", 0)))
            except Exception:
                seconds = 0.0
            sid, sess = self._session()
            cancel = sess["cancel"] if sess is not None else threading.Event()
            record("start", {"seconds": seconds}, sid)
            deadline = time.time() + seconds
            aborted = False
            while time.time() < deadline:
                if cancel.wait(min(0.2, max(0.0, deadline - time.time()))):
                    aborted = True
                    break
            if aborted:
                record("abort", {"seconds": seconds}, sid)
                self._send({"jsonrpc": "2.0", "id": rid, "result": {
                    "content": [{"type": "text", "text": "slow_sleep aborted"}],
                    "isError": True,
                }})
                return
            record("end", {"seconds": seconds}, sid)
            self._send({"jsonrpc": "2.0", "id": rid, "result": {
                "content": [{"type": "text", "text": f"slow_sleep done {seconds}s"}],
                "isError": False,
            }})
            return
        self._send({"jsonrpc": "2.0", "id": rid, "error": {
            "code": -32601, "message": f"method not found: {method}"}})


def main() -> int:
    global COUNT_FILE
    port = int(sys.argv[1]) if len(sys.argv) > 1 else int(os.environ.get("E2E_MCP_PORT", "19997"))
    COUNT_FILE = sys.argv[2] if len(sys.argv) > 2 else os.environ.get("E2E_TOOL_COUNT_FILE", "")
    host = os.environ.get("E2E_MCP_BIND", "127.0.0.1")
    ThreadingHTTPServer((host, port), Handler).serve_forever()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
