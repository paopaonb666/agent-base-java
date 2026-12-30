#!/usr/bin/env python3
"""W6 T20 真 SIGTERM drain + 在途长工具 e2e（独立 worker 进程 + MCP 慢工具）。

流程：worker1 用 tool 模型让 LLM 返回 MCP slow_sleep 工具调用（12s）→ 工具
在途时 SIGTERM worker1（RUN_DRAIN_TIMEOUT_SECONDS=2）→ worker1 优雅让出
run 为 queued（attempt 净减 1），在途工具被协作中止（计数文件只留 start 无 end）
→ worker2 从 cursor.next=tools 续跑、重新执行工具并完成 → 终态 succeeded、
attempt 回到原值，计数文件 starts=2 / ends=1（worker1 中止 + worker2 完成）。
"""
from __future__ import annotations

import argparse
import json
import os
import signal
import subprocess
import sys
import time
import urllib.error
import urllib.request

TERMINAL = {"succeeded", "failed", "cancelled", "resumed"}


def request(method, url, body=None, user="alice", timeout=15.0):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    req.add_header("X-User-Id", user)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read()
            ctype = resp.headers.get("Content-Type", "")
            parsed = json.loads(raw) if raw and "json" in ctype else {}
            return resp.status, parsed
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            parsed = json.loads(raw) if raw else {}
        except Exception:
            parsed = {}
        return e.code, parsed


def wait_health(base, timeout=90.0):
    deadline = time.time() + timeout
    last = ""
    while time.time() < deadline:
        try:
            code, body = request("GET", base + "/health", timeout=3)
            if code == 200:
                return
            last = f"{code} {body}"
        except Exception as exc:
            last = str(exc)
        time.sleep(0.5)
    raise SystemExit(f"[long-tool-e2e] /health 未就绪：{last}")


def get_run(base, run_id):
    code, body = request("GET", f"{base}/v1/runs/{run_id}")
    return body if code == 200 else {}


def wait_status(base, run_id, wanted, timeout=30.0):
    deadline = time.time() + timeout
    last = {}
    while time.time() < deadline:
        last = get_run(base, run_id)
        if last.get("status") in wanted:
            return last
        time.sleep(0.2)
    raise SystemExit(f"[long-tool-e2e] 等待状态 {wanted} 超时：{last}")


def collect_events(base, run_id, user="alice", timeout=30.0):
    req = urllib.request.Request(f"{base}/v1/runs/{run_id}/events?after_seq=0")
    req.add_header("Accept", "text/event-stream")
    req.add_header("X-User-Id", user)
    frames = []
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
                    frames.append((event, eid, "\n".join(data_lines)))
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


def mcp_env(count_file):
    script = os.path.join(os.path.dirname(os.path.abspath(__file__)), "mock_mcp_slow.py")
    servers = {
        "slow": {
            "transport": "stdio",
            "command": sys.executable,
            "args": [script, count_file],
            "timeout_seconds": 30,
        }
    }
    return {
        "MCP_ENABLED": "true",
        "MCP_SERVERS_JSON": json.dumps(servers, separators=(",", ":")),
        "TOOL_TIMEOUT_SECONDS": "25",
    }


def read_tool_events(path):
    if not os.path.isfile(path):
        return []
    events = []
    with open(path, encoding="utf-8") as fh:
        for line in fh:
            line = line.strip()
            if not line:
                continue
            try:
                events.append(json.loads(line))
            except Exception:
                continue
    return events


def wait_tool_starts(path, wanted, timeout=20.0):
    deadline = time.time() + timeout
    events = []
    while time.time() < deadline:
        events = read_tool_events(path)
        if sum(1 for e in events if e.get("event") == "start") >= wanted:
            return events
        time.sleep(0.2)
    raise SystemExit(f"[long-tool-e2e] 等待工具 start={wanted} 超时：{events}")


def start_worker(jar, model, extra_env, log_path):
    env = os.environ.copy()
    env.update(extra_env)
    env["LLM_MODEL"] = model
    cmd = [
        os.environ.get("JAVA_BIN", "java"),
        "-Dloader.main=io.github.paopaonb666.agentbase.entrypoints.worker.RunWorkerMain",
        "-cp", jar,
        "org.springframework.boot.loader.launch.PropertiesLauncher",
    ]
    log = open(log_path, "wb")
    proc = subprocess.Popen(cmd, env=env, stdout=log, stderr=subprocess.STDOUT)
    return proc, log


def stop_worker(proc, log, timeout=15.0):
    if proc.poll() is None:
        try:
            proc.send_signal(signal.SIGTERM)
        except ProcessLookupError:
            pass
    try:
        rc = proc.wait(timeout=timeout)
    except subprocess.TimeoutExpired:
        proc.kill()
        rc = proc.wait(timeout=5)
    log.close()
    return rc


def worker_env(drain_seconds=2):
    return {
        "RUN_EXECUTION_MODE": "queue",
        "RUN_LEASE_SECONDS": "30",
        "RUN_WORKER_MAINTENANCE_ENABLED": "false",
        "RUN_WORKER_RELAY_ENABLED": "false",
        "RUN_DRAIN_TIMEOUT_SECONDS": str(drain_seconds),
        "RUN_WORKER_CONCURRENCY": "1",
    }


def dump_logs(paths):
    for path in paths:
        if os.path.isfile(path):
            print(f"----- {path} tail -----", flush=True)
            with open(path, "rb") as fh:
                print(fh.read()[-4000:].decode("utf-8", "replace"), flush=True)


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--base-url", required=True)
    ap.add_argument("--base-url-off", required=True)
    ap.add_argument("--worker-jar", required=True)
    ap.add_argument("--drain-timeout", type=int, default=2)
    args = ap.parse_args()
    base = args.base_url.rstrip("/")
    base_off = args.base_url_off.rstrip("/")
    wait_health(base)
    wait_health(base_off)
    log_dir = os.environ.get("E2E_LOG_DIR", ".")
    count_file = os.path.join(log_dir, "long-tool-count.jsonl")
    if os.path.exists(count_file):
        os.remove(count_file)
    log1_path = os.path.join(log_dir, "long-tool-worker1.log")
    log2_path = os.path.join(log_dir, "long-tool-worker2.log")
    env1 = {**worker_env(args.drain_timeout), **mcp_env(count_file)}
    worker1, log1 = start_worker(args.worker_jar, "tool", env1, log1_path)
    worker2 = None
    log2 = None
    try:
        thread_id = f"e2e-long-tool-{int(time.time() * 1000)}"
        code, created = request("POST", base + "/v1/runs", {
            "module": "chat", "thread_id": thread_id, "message": "T20 long tool drain"})
        if code != 202:
            raise SystemExit(f"[long-tool-e2e] 创建 run 失败：{code} {created}")
        run_id = created["run_id"]
        running = wait_status(base, run_id, {"running"}, timeout=30.0)
        attempt_before = running.get("attempt")
        if attempt_before != 1:
            raise SystemExit(f"[long-tool-e2e] claim 后 attempt 应为 1：{running}")
        wait_tool_starts(count_file, 1)
        time.sleep(0.5)
        rc = stop_worker(worker1, log1, timeout=args.drain_timeout + 15.0)
        print(f"[long-tool-e2e] worker1 SIGTERM 退出码={rc}", flush=True)
        if rc not in (0, 143, -signal.SIGTERM):
            raise SystemExit(f"[long-tool-e2e] worker1 SIGTERM 退出码 {rc}（期望 0/143）")
        queued = wait_status(base, run_id, {"queued", "succeeded", "failed", "cancelled"},
                             timeout=15.0)
        if queued.get("status") != "queued":
            raise SystemExit(f"[long-tool-e2e] drain 后应让出为 queued：{queued}")
        if queued.get("attempt") != attempt_before - 1:
            raise SystemExit(f"[long-tool-e2e] 让出后 attempt 应净减 1：{queued}")
        events_after_drain = read_tool_events(count_file)
        starts_after_drain = sum(1 for e in events_after_drain if e.get("event") == "start")
        ends_after_drain = sum(1 for e in events_after_drain if e.get("event") == "end")
        if starts_after_drain != 1 or ends_after_drain != 0:
            raise SystemExit(f"[long-tool-e2e] worker1 工具应被中止（start=1/end=0）："
                             f"{events_after_drain}")

        worker2, log2 = start_worker(args.worker_jar, "tool", env1, log2_path)
        final = wait_status(base, run_id, TERMINAL, timeout=45.0)
        if final.get("status") != "succeeded":
            raise SystemExit(f"[long-tool-e2e] 新 worker 续跑未成功：{final}")
        if final.get("attempt") != attempt_before:
            raise SystemExit(f"[long-tool-e2e] 新 worker claim 后 attempt 应回到原值：{final}")
        events = read_tool_events(count_file)
        starts = sum(1 for e in events if e.get("event") == "start")
        ends = sum(1 for e in events if e.get("event") == "end")
        if starts != 2 or ends != 1:
            raise SystemExit(f"[long-tool-e2e] 工具计数应 starts=2/ends=1：{events}")
        final_events = collect_events(base_off, run_id)
        types = [name for name, _, _ in final_events]
        if types.count("tool_call") != 2:
            raise SystemExit(f"[long-tool-e2e] 终态事件应恰有一对 tool_call start/end：{types}")
        if types.count("done") != 1:
            raise SystemExit(f"[long-tool-e2e] 终态事件 done 应恰一次：{types}")
        if "delta" not in types:
            raise SystemExit(f"[long-tool-e2e] 终态事件缺 delta：{types}")
        code, usage = request("GET", f"{base}/v1/runs/{run_id}/usage")
        if code != 200:
            raise SystemExit(f"[long-tool-e2e] usage 查询失败：{code} {usage}")
        rc2 = stop_worker(worker2, log2, timeout=15.0)
        if rc2 not in (0, 143, -signal.SIGTERM):
            raise SystemExit(f"[long-tool-e2e] worker2 SIGTERM 退出码 {rc2}（期望 0/143）")
        print(f"[long-tool-e2e] OK run={run_id} attempt={attempt_before} -> queued -> "
              f"{final.get('status')} tool_starts={starts} tool_ends={ends}", flush=True)
    except SystemExit:
        dump_logs([log1_path, log2_path, count_file])
        raise
    finally:
        if worker1.poll() is None:
            stop_worker(worker1, log1)
        if worker2 is not None and worker2.poll() is None:
            stop_worker(worker2, log2)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
