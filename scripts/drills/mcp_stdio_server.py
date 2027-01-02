#!/usr/bin/env python3
"""确定性本地 MCP stdio server（P0-4 演练用，仅 Python 标准库）。

实现行式 JSON-RPC 2.0：initialize / notifications/initialized / ping /
tools/list / tools/call。提供 echo、add、fail、crash 四个工具：

- echo：返回 ``echo:<text>``，验证普通工具调用；
- add：返回 ``sum:<a+b>``，验证结构化参数；
- fail：返回 ``isError=true`` 的结果，验证错误归一；
- crash：立即退出进程（不写响应），验证客户端断线检测与惰性重连。

诊断只写 stderr，stdout 只输出协议行。
"""

from __future__ import annotations

import json
import sys

SERVER_NAME = "agent-base-drill-mcp"
SERVER_VERSION = "1.0.0"
DEFAULT_PROTOCOL = "2025-03-26"

TOOLS = [
    {
        "name": "echo",
        "description": "确定性回声工具：返回 echo:<text>（本地演练用）。",
        "inputSchema": {
            "type": "object",
            "properties": {"text": {"type": "string"}},
            "required": ["text"],
        },
    },
    {
        "name": "add",
        "description": "确定性加法工具：返回 sum:<a+b>（本地演练用）。",
        "inputSchema": {
            "type": "object",
            "properties": {"a": {"type": "integer"}, "b": {"type": "integer"}},
            "required": ["a", "b"],
        },
    },
    {
        "name": "fail",
        "description": "始终返回 isError 结果的工具（错误归一演练用）。",
        "inputSchema": {"type": "object", "properties": {}},
    },
    {
        "name": "crash",
        "description": "立即退出进程以模拟 server 崩溃（断线重连演练用）。",
        "inputSchema": {"type": "object", "properties": {}},
    },
]


def _log(message: str) -> None:
    sys.stderr.write(f"[mcp-drill] {message}\n")
    sys.stderr.flush()


def _text_result(text: str, is_error: bool = False) -> dict:
    return {"content": [{"type": "text", "text": text}], "isError": is_error}


def _handle_tool_call(params: dict) -> dict:
    name = params.get("name")
    args = params.get("arguments") or {}
    if name == "echo":
        return _text_result("echo:" + str(args.get("text", "")))
    if name == "add":
        try:
            total = int(args.get("a", 0)) + int(args.get("b", 0))
        except (TypeError, ValueError):
            return _text_result("add 需要整数 a/b", is_error=True)
        return _text_result("sum:" + str(total))
    if name == "fail":
        return _text_result("drill failure", is_error=True)
    if name == "crash":
        _log("crash requested; exiting")
        sys.stderr.flush()
        sys.exit(3)
    return _text_result(f"unknown tool: {name}", is_error=True)


def _handle(message: dict):
    method = message.get("method")
    msg_id = message.get("id")
    params = message.get("params") or {}
    if msg_id is None:
        return None
    if method == "initialize":
        protocol = params.get("protocolVersion") or DEFAULT_PROTOCOL
        return {
            "jsonrpc": "2.0",
            "id": msg_id,
            "result": {
                "protocolVersion": protocol,
                "capabilities": {"tools": {"listChanged": False}},
                "serverInfo": {"name": SERVER_NAME, "version": SERVER_VERSION},
            },
        }
    if method == "ping":
        return {"jsonrpc": "2.0", "id": msg_id, "result": {}}
    if method == "tools/list":
        return {"jsonrpc": "2.0", "id": msg_id, "result": {"tools": TOOLS}}
    if method == "tools/call":
        return {"jsonrpc": "2.0", "id": msg_id, "result": _handle_tool_call(params)}
    return {
        "jsonrpc": "2.0",
        "id": msg_id,
        "error": {"code": -32601, "message": f"Method not found: {method}"},
    }


def main() -> int:
    sys.stdin.reconfigure(encoding="utf-8", errors="replace")
    sys.stdout.reconfigure(encoding="utf-8", newline="\n")
    _log(f"started pid={__import__('os').getpid()}")
    for raw in sys.stdin:
        line = raw.strip()
        if not line:
            continue
        try:
            message = json.loads(line)
        except json.JSONDecodeError as exc:
            _log(f"bad json: {exc}")
            continue
        reply = _handle(message)
        if reply is not None:
            sys.stdout.write(json.dumps(reply, ensure_ascii=False, separators=(",", ":")) + "\n")
            sys.stdout.flush()
    _log("stdin closed; exiting")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
