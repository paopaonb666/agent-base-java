#!/usr/bin/env python3
"""零依赖 MCP stdio mock：提供 sleep 工具（slow_sleep），记录调用 start/end 计数。

用法：python3 scripts/e2e/mock_mcp_slow.py <count-file>
每次 tools/call 把 {"event":"start"|"end","tool":"sleep",...} 追加为一行 JSON。
"""
from __future__ import annotations

import json
import os
import sys
import time


def main() -> int:
    count_file = sys.argv[1] if len(sys.argv) > 1 else os.environ.get("E2E_TOOL_COUNT_FILE", "")
    if not count_file:
        print("mock_mcp_slow: count file argument is required", file=sys.stderr)
        return 2

    def record(event: str, args: dict) -> None:
        try:
            with open(count_file, "a", encoding="utf-8") as fh:
                fh.write(json.dumps({
                    "event": event,
                    "tool": "sleep",
                    "args": args,
                    "pid": os.getpid(),
                    "ts": time.time(),
                }, ensure_ascii=False) + "\n")
        except OSError:
            pass

    def send(obj: dict) -> None:
        sys.stdout.write(json.dumps(obj, ensure_ascii=False) + "\n")
        sys.stdout.flush()

    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            req = json.loads(line)
        except Exception:
            continue
        method = req.get("method")
        rid = req.get("id")
        if method == "initialize":
            send({"jsonrpc": "2.0", "id": rid, "result": {
                "protocolVersion": "2024-11-05",
                "capabilities": {"tools": {}},
                "serverInfo": {"name": "mock-slow", "version": "1.0"},
            }})
        elif method == "notifications/initialized":
            continue
        elif method == "tools/list":
            send({"jsonrpc": "2.0", "id": rid, "result": {"tools": [{
                "name": "sleep",
                "description": "Mock long-running tool: sleep for the requested seconds.",
                "inputSchema": {
                    "type": "object",
                    "properties": {"seconds": {"type": "number"}},
                    "required": ["seconds"],
                },
            }]}})
        elif method == "tools/call":
            params = req.get("params") or {}
            args = params.get("arguments") or {}
            try:
                seconds = max(0.0, float(args.get("seconds", 0)))
            except Exception:
                seconds = 0.0
            record("start", {"seconds": seconds})
            if seconds > 0:
                time.sleep(seconds)
            record("end", {"seconds": seconds})
            send({"jsonrpc": "2.0", "id": rid, "result": {
                "content": [{"type": "text", "text": f"slow_sleep done {seconds}s"}],
                "isError": False,
            }})
        elif rid is not None:
            send({"jsonrpc": "2.0", "id": rid, "error": {
                "code": -32601, "message": f"method not found: {method}"}})
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
