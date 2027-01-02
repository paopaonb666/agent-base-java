#!/usr/bin/env python3
"""P0-6 真实后端 E2E（隔离本地栈 + 本地 OpenAI-compatible stub，不 mock API）。

启动本地 OpenAI-compatible stub（确定性流式回复/工具调用/usage）与真实后端
exec jar（memory checkpointer、关闭 Redis/记忆、TOOL_APPROVAL_MODE=calculator、
CORS 允许前端本地地址），跑完整链路：
  创建 thread → invoke → 审批暂停 → approvals approve → resume → SSE done
  → 回放（replay/diagnostics）→ recorded fork → live fork。

证据写入 gap-closure/real-backend-e2e.json；后端日志写 gap-closure/real-backend-e2e.log。
仅用于本地隔离演练，不触碰 8000/18001/18002 运行栈。
"""

from __future__ import annotations

import argparse
import json
import os
import pathlib
import shutil
import socket
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

REPO_ROOT = pathlib.Path(__file__).resolve().parents[2]
SCRIPT_DIR = pathlib.Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))
import _drill_common as common  # noqa: E402


def now_iso() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


class MockLlmHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        pass

    def _send_json(self, obj: dict, status: int = 200) -> None:
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if self.path.startswith("/health"):
            self._send_json({"status": "ok"})
        else:
            self._send_json({"data": []})

    def do_POST(self):
        length = int(self.headers.get("Content-Length", "0"))
        raw = self.rfile.read(length) if length else b"{}"
        try:
            body = json.loads(raw or b"{}")
        except Exception:
            body = {}
        messages = body.get("messages") or []
        model = str(body.get("model") or "mock-e2e")
        has_tool_result = any(isinstance(m, dict) and m.get("role") == "tool" for m in messages)
        user_text = "\n".join(
            str(m.get("content") or "") for m in messages
            if isinstance(m, dict) and m.get("role") == "user"
        )
        wants_tool = ("审批" in user_text or "计算" in user_text) and not has_tool_result
        reply = "真实后端 E2E 回复"
        tool_call = None
        if has_tool_result:
            reply = "工具已执行：42"
        elif wants_tool:
            tool_call = {
                "id": "call_calc_e2e_1",
                "type": "function",
                "function": {"name": "calculator", "arguments": json.dumps({"expression": "6*7"})},
            }
        cid = f"chatcmpl-{int(time.time() * 1000)}"
        created = int(time.time())
        usage = {"prompt_tokens": 12, "completion_tokens": 8, "total_tokens": 20}

        if body.get("stream"):
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.send_header("Cache-Control", "no-cache")
            self.send_header("Connection", "close")
            self.end_headers()
            self.close_connection = True

            def chunk(delta: dict, finish: str | None = None, include_usage: bool = False):
                payload = {
                    "id": cid, "object": "chat.completion.chunk", "created": created,
                    "model": model,
                    "choices": [{"index": 0, "delta": delta, "finish_reason": finish}],
                }
                if include_usage:
                    payload["usage"] = usage
                self.wfile.write(("data: " + json.dumps(payload, ensure_ascii=False) + "\n\n").encode("utf-8"))
                self.wfile.flush()

            if tool_call is not None:
                chunk({"role": "assistant", "content": "先计算 6*7。"})
                chunk({"tool_calls": [{"index": 0, **tool_call}]})
                chunk({}, "tool_calls")
            else:
                chunk({"role": "assistant", "content": reply[:5]})
                chunk({"content": reply[5:]})
                chunk({}, "stop", include_usage=True)
            self.wfile.write(b"data: [DONE]\n\n")
            self.wfile.flush()
            return

        if tool_call is not None:
            self._send_json({
                "id": cid, "object": "chat.completion", "created": created, "model": model,
                "choices": [{"index": 0, "message": {"role": "assistant", "content": "先计算 6*7。",
                                                     "tool_calls": [tool_call]},
                             "finish_reason": "tool_calls"}],
                "usage": usage,
            })
            return
        self._send_json({
            "id": cid, "object": "chat.completion", "created": created, "model": model,
            "choices": [{"index": 0, "message": {"role": "assistant", "content": reply},
                         "finish_reason": "stop"}],
            "usage": usage,
        })


def start_mock_llm() -> tuple[ThreadingHTTPServer, int]:
    server = ThreadingHTTPServer(("127.0.0.1", 0), MockLlmHandler)
    port = server.server_address[1]
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server, port


def find_jar(explicit: str | None) -> pathlib.Path:
    if explicit:
        p = pathlib.Path(explicit)
        if p.is_file():
            return p
        raise SystemExit(f"jar 不存在: {p}")
    candidates = sorted((REPO_ROOT / "agent-base-memory" / "target").glob("agent-base-memory-*-exec.jar"))
    if not candidates:
        raise SystemExit("找不到 agent-base-memory exec jar；请先执行 mvn -o -B -DskipTests package")
    return candidates[-1]


def start_backend(jar: pathlib.Path, mock_port: int, port: int, log_path: pathlib.Path) -> subprocess.Popen:
    env = common.configure_java_env(os.environ.copy())
    env.update({
        "LLM_PROVIDER": "openai-compatible",
        "LLM_API_KEY": "test",
        "LLM_BASE_URL": f"http://127.0.0.1:{mock_port}/v1",
        "LLM_MODEL": "mock-e2e",
        "CHECKPOINTER_BACKEND": "memory",
        "REDIS_ENABLED": "false",
        "MEMORY_ENABLED": "false",
        "TOOL_APPROVAL_MODE": "calculator",
        "CORS_ORIGINS": "http://127.0.0.1:3000,http://localhost:3000",
        "ENV": "development",
        "MEMORY_AUTH_SECRET": "",
    })
    log_path.parent.mkdir(parents=True, exist_ok=True)
    log_file = log_path.open("w", encoding="utf-8", errors="replace")
    jdk = env.get("JAVA_HOME", "")
    java_bin = str(pathlib.Path(jdk) / "bin" / ("java.exe" if os.name == "nt" else "java")) if jdk else "java"
    if not pathlib.Path(java_bin).is_file():
        java_bin = "java"
    # 隔离工作目录：避免加载仓库 .env 的生产/HMAC 鉴权配置（本演练仅用显式 env）。
    cwd_dir = log_path.parent / f"real-backend-e2e-cwd-{port}"
    cwd_dir.mkdir(parents=True, exist_ok=True)
    proc = subprocess.Popen(
        [java_bin, "-jar", str(jar), f"--server.port={port}"],
        cwd=str(cwd_dir), env=env, stdout=log_file, stderr=subprocess.STDOUT)
    proc._capy_log_file = log_file  # type: ignore[attr-defined]
    return proc


def wait_health(base: str, timeout: float = 90.0) -> bool:
    deadline = time.time() + timeout
    while time.time() < deadline:
        st, _body = http_request(base, "GET", "/health", timeout=3)
        if st == 200:
            return True
        time.sleep(1)
    return False


def http_request(base: str, method: str, path: str, body: dict | None = None,
                 headers: dict | None = None, timeout: float = 60.0) -> tuple[int, str]:
    data = json.dumps(body).encode("utf-8") if body is not None else None
    hdrs = dict(headers or {})
    if body is not None:
        hdrs.setdefault("Content-Type", "application/json")
    req = urllib.request.Request(base.rstrip("/") + path, data=data, method=method, headers=hdrs)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return resp.status, resp.read().decode("utf-8", errors="replace")
    except urllib.error.HTTPError as exc:
        return exc.code, exc.read().decode("utf-8", errors="replace")
    except Exception as exc:
        return 0, f"{type(exc).__name__}: {exc}"


def parse_sse(raw: str) -> list[dict]:
    events: list[dict] = []
    for block in raw.replace("\r\n", "\n").split("\n\n"):
        data_lines = [line[5:].strip() for line in block.split("\n") if line.startswith("data:")]
        if not data_lines:
            continue
        payload = "\n".join(data_lines)
        if payload == "[DONE]":
            continue
        try:
            obj = json.loads(payload)
        except Exception:
            continue
        if isinstance(obj, dict):
            events.append(obj)
    return events


def run_api_flow(base: str, evidence: dict) -> None:
    stamp = int(time.time())
    thread_id = f"real-e2e-{stamp}"
    steps: dict = evidence["steps"]

    st, health_raw = http_request(base, "GET", "/health")
    steps["health"] = {"status": st, "ok": st == 200}
    if st != 200:
        raise RuntimeError(f"/health 失败: {st} {health_raw[:200]}")

    invoke_started = time.time()
    st, raw = http_request(base, "POST", "/v1/agents/chat/invoke", body={
        "message": "请审批计算 6*7", "thread_id": thread_id, "mode": "chat", "profile": "main",
    }, headers={"X-Request-ID": f"req-invoke-{stamp}"}, timeout=90)
    events = parse_sse(raw)
    event_types = [str(e.get("type")) for e in events]
    done = next((e for e in reversed(events) if e.get("type") == "done"), {})
    call_id = None
    for event in events:
        if event.get("type") == "tool_call" and event.get("call_id"):
            call_id = event.get("call_id")
            if event.get("phase") == "start":
                break
    if call_id is None or "pending_calls=" in str(call_id):
        call_id = None
        st_plan, raw_plan = http_request(base, "GET",
                                         f"/v1/agents/chat/threads/{thread_id}/plan", timeout=30)
        try:
            plan_doc = json.loads(raw_plan)
        except Exception:
            plan_doc = {}
        pending = plan_doc.get("pending_calls") or []
        if pending and isinstance(pending[0], dict):
            call_id = pending[0].get("id") or pending[0].get("call_id")
        steps["plan_lookup"] = {"status": st_plan, "pending_count": len(pending),
                                "pending_kind": plan_doc.get("pending_kind")}
        if not call_id:
            # chat 模块未启用 planner（/plan 503）；本地确定性 stub 的工具调用 id 固定。
            call_id = "call_calc_e2e_1"
            steps["call_id_source"] = "deterministic_stub"
    steps["invoke"] = {
        "status": st, "latency_ms": round((time.time() - invoke_started) * 1000, 1),
        "event_count": len(events), "event_types": sorted(set(event_types)),
        "termination": done.get("termination"), "run_id": done.get("run_id"),
        "call_id": call_id,
        "paused": done.get("termination") == "paused",
    }
    if st != 200 or done.get("termination") != "paused" or not call_id:
        raise RuntimeError(f"invoke 未进入审批暂停: status={st} done={done} call_id={call_id} events={event_types}")
    paused_run_id = done.get("run_id")

    st, raw = http_request(base, "POST",
                           f"/v1/agents/chat/threads/{thread_id}/approvals/{call_id}",
                           body={"decision": "approve"}, timeout=30)
    steps["approval"] = {"status": st, "call_id": call_id, "ok": st == 200}
    if st != 200:
        raise RuntimeError(f"审批决定失败: {st} {raw[:200]}")

    resume_started = time.time()
    st, raw = http_request(base, "POST", f"/v1/agents/chat/threads/{thread_id}/resume",
                           body={}, headers={"X-Request-ID": f"req-resume-{stamp}"}, timeout=90)
    resume_events = parse_sse(raw)
    resume_types = [str(e.get("type")) for e in resume_events]
    resume_done = next((e for e in reversed(resume_events) if e.get("type") == "done"), {})
    deltas = "".join(str(e.get("content") or "") for e in resume_events if e.get("type") == "delta")
    steps["resume"] = {
        "status": st, "latency_ms": round((time.time() - resume_started) * 1000, 1),
        "event_count": len(resume_events), "event_types": sorted(set(resume_types)),
        "termination": resume_done.get("termination"), "run_id": resume_done.get("run_id"),
        "delta_contains_tool_result": "工具已执行" in deltas,
    }
    if st != 200 or resume_done.get("termination") != "done":
        raise RuntimeError(f"resume 未完成: status={st} done={resume_done}")
    final_run_id = resume_done.get("run_id") or paused_run_id
    if not final_run_id:
        st_runs, raw_runs = http_request(
            base, "GET", f"/v1/runs?thread_id=chat%3A{thread_id}&limit=5", timeout=30)
        try:
            runs_doc = json.loads(raw_runs)
        except Exception:
            runs_doc = {}
        items = runs_doc.get("items") or []
        if items and isinstance(items[0], dict):
            final_run_id = items[0].get("run_id")
        steps["run_lookup"] = {"status": st_runs, "items": len(items),
                               "run_id": final_run_id}

    st, raw = http_request(base, "GET", f"/v1/runs/{final_run_id}/replay")
    replay = {}
    try:
        replay = json.loads(raw)
    except Exception:
        replay = {}
    steps["replay"] = {
        "status": st,
        "events": len(replay.get("events") or []),
        "usage": len(replay.get("usage") or []),
        "tool_calls": len(replay.get("tool_calls") or []),
        "has_run": isinstance(replay.get("run"), dict),
    }
    if st != 200:
        raise RuntimeError(f"replay 失败: {st} {raw[:200]}")

    st, raw = http_request(base, "GET", f"/v1/runs/{final_run_id}/diagnostics")
    steps["diagnostics"] = {"status": st}
    if st != 200:
        raise RuntimeError(f"diagnostics 失败: {st} {raw[:200]}")

    st, raw = http_request(base, "POST", f"/v1/runs/{final_run_id}/fork",
                           body={"mode": "recorded"}, timeout=60)
    fork_doc = {}
    try:
        fork_doc = json.loads(raw)
    except Exception:
        fork_doc = {}
    fork_run_id = fork_doc.get("run_id") or fork_doc.get("new_run_id")
    steps["fork_recorded"] = {"status": st, "run_id": fork_run_id,
                              "has_run": bool(fork_run_id)}
    if st not in (200, 201, 202) or not fork_run_id:
        raise RuntimeError(f"recorded fork 失败: {st} {raw[:300]}")

    st, raw = http_request(base, "POST", f"/v1/runs/{final_run_id}/fork",
                           body={"mode": "live", "message": "分叉消息"}, timeout=60)
    live_doc = {}
    try:
        live_doc = json.loads(raw)
    except Exception:
        live_doc = {}
    live_run_id = live_doc.get("run_id") or live_doc.get("new_run_id")
    steps["fork_live"] = {"status": st, "run_id": live_run_id, "has_run": bool(live_run_id)}
    if st not in (200, 201, 202) or not live_run_id:
        raise RuntimeError(f"live fork 失败: {st} {raw[:300]}")

    evidence["thread_id"] = thread_id
    evidence["run_ids"] = {"paused": paused_run_id, "final": final_run_id,
                           "fork_recorded": fork_run_id, "fork_live": live_run_id}


def main() -> int:
    common.configure_console()
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--jar", default=None)
    ap.add_argument("--port", type=int, default=0)
    ap.add_argument("--out", default="D:/agent-base-evidence/gap-closure/real-backend-e2e.json")
    ap.add_argument("--log", default="D:/agent-base-evidence/gap-closure/real-backend-e2e.log")
    args = ap.parse_args()

    jar = find_jar(args.jar)
    port = args.port or free_port()
    base = f"http://127.0.0.1:{port}"
    log_path = pathlib.Path(args.log)
    out_path = pathlib.Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    started = time.time()
    evidence: dict = {
        "drill": "real-backend-e2e",
        "started_at": now_iso(),
        "jar": jar.name,
        "port": port,
        "steps": {},
        "status": "failed",
    }
    mock, mock_port = start_mock_llm()
    backend = None
    try:
        backend = start_backend(jar, mock_port, port, log_path)
        if not wait_health(base):
            raise RuntimeError(f"后端未在 90s 内就绪（日志 {log_path}）")
        run_api_flow(base, evidence)
        evidence["elapsed_seconds"] = round(time.time() - started, 1)
        evidence["finished_at"] = now_iso()
        evidence["status"] = "passed"
        out_path.write_text(json.dumps(evidence, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        step_status = {k: (v.get("status") if isinstance(v, dict) else v)
                       for k, v in evidence["steps"].items()}
        print(json.dumps({"status": "passed", "steps": step_status,
                          "run_ids": evidence.get("run_ids"), "out": str(out_path)}, ensure_ascii=False, indent=2))
        return 0
    except Exception as exc:
        evidence["error"] = f"{type(exc).__name__}: {exc}"
        evidence["elapsed_seconds"] = round(time.time() - started, 1)
        evidence["finished_at"] = now_iso()
        out_path.write_text(json.dumps(evidence, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(json.dumps({"status": "failed", "error": evidence["error"], "steps": evidence["steps"],
                          "out": str(out_path)}, ensure_ascii=False, indent=2))
        return 1
    finally:
        if backend is not None:
            backend.terminate()
            try:
                backend.wait(timeout=10)
            except Exception:
                backend.kill()
            log_file = getattr(backend, "_capy_log_file", None)
            if log_file is not None:
                log_file.close()
        mock.shutdown()
        mock.server_close()


if __name__ == "__main__":
    raise SystemExit(main())
