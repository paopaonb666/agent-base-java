#!/usr/bin/env python3
"""W6 run 协议 e2e（零依赖 stdlib）：POST /v1/runs → SSE /events → 详情/用量。

用法：
  python3 scripts/e2e/run_protocol_e2e.py --base-url http://127.0.0.1:18081 \
      --tier live|off --user alice
校验：
  - POST /v1/runs 返回 202 + run_id；
  - GET /v1/runs/{id}/events 收到合法 SSE 帧（data JSON type == event），最终收到 done；
  - 终态 run.status=succeeded；
  - GET /v1/runs/{id}/usage 与 /v1/usage 返回 200 且属主隔离（另一用户 404）。
  live 档（queue+redis-stream）允许实时帧无 id；off 档（提交视图）至少一帧带 id。
"""
from __future__ import annotations

import argparse
import json
import sys
import time
import urllib.error
import urllib.request

TERMINAL = {"succeeded", "failed", "cancelled", "resumed"}


def request(method: str, url: str, body: dict | None = None, user: str | None = None,
            timeout: float = 15.0) -> tuple[int, dict, bytes]:
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    if user:
        req.add_header("X-User-Id", user)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read()
            ctype = resp.headers.get("Content-Type", "")
            parsed = json.loads(raw) if raw and "json" in ctype else {}
            return resp.status, parsed, raw
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            parsed = json.loads(raw) if raw else {}
        except Exception:
            parsed = {}
        return e.code, parsed, raw


def wait_health(base: str, timeout: float = 90.0) -> None:
    deadline = time.time() + timeout
    last = ""
    while time.time() < deadline:
        try:
            code, body, _ = request("GET", base + "/health", timeout=3)
            if code == 200:
                return
            last = f"HTTP {code} {body}"
        except Exception as exc:
            last = str(exc)
        time.sleep(0.5)
    raise SystemExit(f"[e2e] /health 未就绪（{base}）：{last}")


def create_run(base: str, user: str, message: str) -> str:
    thread_id = f"e2e-{int(time.time() * 1000)}"
    code, body, raw = request("POST", base + "/v1/runs",
                              {"module": "chat", "thread_id": thread_id, "message": message}, user)
    if code != 202:
        raise SystemExit(f"[e2e] POST /v1/runs 期望 202，实际 {code}: {raw!r}")
    run_id = body.get("run_id")
    if not run_id:
        raise SystemExit(f"[e2e] 响应缺少 run_id: {body}")
    return run_id


def collect_sse(url: str, user: str, timeout: float = 90.0) -> list[tuple[str, str | None, dict]]:
    req = urllib.request.Request(url)
    req.add_header("Accept", "text/event-stream")
    req.add_header("X-User-Id", user)
    frames: list[tuple[str, str | None, dict]] = []
    deadline = time.time() + timeout
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        event, eid, data_lines = None, None, []
        while time.time() < deadline:
            line = resp.readline()
            if not line:
                break
            text = line.decode("utf-8", "replace").rstrip("\r\n")
            if text == "":
                if data_lines:
                    payload_raw = "\n".join(data_lines)
                    try:
                        payload = json.loads(payload_raw)
                    except Exception:
                        payload = {}
                    frames.append((event or "message", eid, payload))
                    if event in ("done", "error"):
                        break
                event, eid, data_lines = None, None, []
                continue
            if text.startswith("event:"):
                event = text[len("event:"):].strip()
            elif text.startswith("id:"):
                eid = text[len("id:"):].strip()
            elif text.startswith("data:"):
                data_lines.append(text[len("data:"):].lstrip(" "))
    return frames


def wait_terminal(base: str, run_id: str, user: str, timeout: float = 90.0) -> dict:
    deadline = time.time() + timeout
    last = {}
    while time.time() < deadline:
        code, body, _ = request("GET", f"{base}/v1/runs/{run_id}", user=user)
        if code == 200:
            last = body
            if body.get("status") in TERMINAL:
                return body
        time.sleep(0.3)
    raise SystemExit(f"[e2e] run 未在 {timeout}s 内终态：{last}")


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--base-url", required=True)
    ap.add_argument("--tier", choices=["live", "off", "inline"], default="inline")
    ap.add_argument("--user", default="alice")
    ap.add_argument("--timeout", type=float, default=90.0)
    args = ap.parse_args()
    base = args.base_url.rstrip("/")
    wait_health(base)

    run_id = create_run(base, args.user, "W6 e2e 你好")
    frames = collect_sse(f"{base}/v1/runs/{run_id}/events?after_seq=0", args.user, args.timeout)
    if not frames:
        raise SystemExit("[e2e] SSE 未收到任何帧")
    for name, eid, payload in frames:
        if payload.get("type") not in (None, name):
            raise SystemExit(f"[e2e] 帧 type 与 event 不一致：event={name} payload={payload}")
    types = [name for name, _, _ in frames]
    if "done" not in types:
        raise SystemExit(f"[e2e] SSE 缺少 done 帧：{types}")
    if args.tier == "off":
        if not any(eid is not None for _, eid, _ in frames):
            raise SystemExit(f"[e2e] off 提交视图应带 id：{frames}")
    if args.tier == "live":
        if any(eid is not None for _, eid, _ in frames):
            raise SystemExit(f"[e2e] live 帧应无 id（Redis Stream 桥接路径）：{frames}")
    run = wait_terminal(base, run_id, args.user, args.timeout)
    if run.get("status") != "succeeded":
        raise SystemExit(f"[e2e] run 终态非 succeeded：{run}")
    code, usage, _ = request("GET", f"{base}/v1/runs/{run_id}/usage", user=args.user)
    if code != 200:
        raise SystemExit(f"[e2e] GET run usage 期望 200，实际 {code}: {usage}")
    code, daily, _ = request("GET", f"{base}/v1/usage", user=args.user)
    if code != 200:
        raise SystemExit(f"[e2e] GET /v1/usage 期望 200，实际 {code}: {daily}")
    code, _, _ = request("GET", f"{base}/v1/runs/{run_id}", user="mallory")
    if code != 404:
        raise SystemExit(f"[e2e] 跨用户读取期望 404，实际 {code}")
    print(f"[e2e] OK tier={args.tier} run={run_id} frames={len(frames)} types={types}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
