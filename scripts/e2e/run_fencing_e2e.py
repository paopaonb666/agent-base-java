#!/usr/bin/env python3
"""W6 真进程接管 e2e（T1 kill -9 / T15 SIGSTOP 僵尸 fencing）。

前提：app（queue 模式 + outbox relay）与 mock LLM（slow 模型 sleep 10s）已运行，
MySQL/RabbitMQ/Redis 可达。脚本直接 spawn 独立 agent-base-run-worker 进程：

1) T1：worker1 慢 LLM 在途 → SIGKILL（kill -9，无优雅让出）→ 租约过期后
   worker2 维护线程自动接管并完成（attempt=2）。
2) T15：worker1 慢 LLM 在途 → SIGSTOP 冻结 → 租约过期 → worker2 接管完成 →
   SIGCONT 复活旧 worker → 旧 worker 收到模型响应后提交被 fencing 拒绝
   （日志出现“租约丢失”），run 事件流在复活前后完全一致（零迟到写入）。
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


def wait_tool_events(path, predicate, timeout=20.0):
    deadline = time.time() + timeout
    events = []
    while time.time() < deadline:
        events = read_tool_events(path)
        if predicate(events):
            return events
        time.sleep(0.25)
    raise SystemExit(f"[fencing-e2e] 工具计数未达预期：{events}")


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
    raise SystemExit(f"[fencing-e2e] /health 未就绪：{last}")


def get_run(base, run_id):
    code, body = request("GET", f"{base}/v1/runs/{run_id}")
    return body if code == 200 else {}


def wait_status(base, run_id, wanted, timeout=45.0):
    deadline = time.time() + timeout
    last = {}
    while time.time() < deadline:
        last = get_run(base, run_id)
        if last.get("status") in wanted:
            return last
        time.sleep(0.25)
    raise SystemExit(f"[fencing-e2e] 等待状态 {wanted} 超时：{last}")


def create_run(base):
    thread_id = f"e2e-fencing-{int(time.time() * 1000)}"
    code, created = request("POST", base + "/v1/runs", {
        "module": "chat", "thread_id": thread_id, "message": "W6 fencing e2e"})
    if code != 202:
        raise SystemExit(f"[fencing-e2e] 创建 run 失败：{code} {created}")
    return created["run_id"]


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


def wait_log(path, needle, timeout=20.0):
    deadline = time.time() + timeout
    text = ""
    while time.time() < deadline:
        if os.path.isfile(path):
            with open(path, "rb") as fh:
                text = fh.read().decode("utf-8", "replace")
            if needle in text:
                return
        time.sleep(0.25)
    raise SystemExit(f"[fencing-e2e] 日志 {path} 未出现 {needle!r}：\n{text[-4000:]}")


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
                    payload = "\n".join(data_lines)
                    frames.append((event, eid, payload))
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


def worker_env(lease_seconds, maintenance, reaper_seconds=1, drain_seconds=2, concurrency=2):
    return {
        "RUN_EXECUTION_MODE": "queue",
        "RUN_LEASE_SECONDS": str(lease_seconds),
        "RUN_WORKER_MAINTENANCE_ENABLED": "true" if maintenance else "false",
        "RUN_WORKER_RELAY_ENABLED": "false",
        "RUN_REAPER_INTERVAL_SECONDS": str(reaper_seconds),
        "RUN_DRAIN_TIMEOUT_SECONDS": str(drain_seconds),
        "RUN_WORKER_CONCURRENCY": str(concurrency),
    }


def t1_kill9_takeover(base, jar, log_dir):
    run_id = create_run(base)
    worker1, log1 = start_worker(jar, "slow", worker_env(3, False, concurrency=1),
                                 os.path.join(log_dir, "fencing-t1-worker1.log"))
    worker2 = None
    log2 = None
    try:
        running = wait_status(base, run_id, {"running"}, timeout=30.0)
        if running.get("attempt") != 1:
            raise SystemExit(f"[fencing-e2e] T1 claim 后 attempt 应为 1：{running}")
        time.sleep(1.0)
        if worker1.poll() is not None:
            raise SystemExit(f"[fencing-e2e] T1 worker1 提前退出 rc={worker1.returncode}")
        os.kill(worker1.pid, signal.SIGKILL)
        worker1.wait(timeout=5)
        log1.close()
        worker2, log2 = start_worker(jar, "mock", worker_env(3, True),
                                     os.path.join(log_dir, "fencing-t1-worker2.log"))
        final = wait_status(base, run_id, TERMINAL, timeout=45.0)
        if final.get("status") != "succeeded":
            raise SystemExit(f"[fencing-e2e] T1 接管后未成功：{final}")
        if final.get("attempt") != 2:
            raise SystemExit(f"[fencing-e2e] T1 接管后 attempt 应为 2：{final}")
        code, usage = request("GET", f"{base}/v1/runs/{run_id}/usage")
        if code != 200:
            raise SystemExit(f"[fencing-e2e] T1 usage 查询失败：{code} {usage}")
        print(f"[fencing-e2e] T1 OK kill -9 后接管 run={run_id} attempt={final.get('attempt')}",
              flush=True)
    finally:
        if worker1.poll() is None:
            stop_worker(worker1, log1)
        if worker2 is not None:
            stop_worker(worker2, log2)


def t15_sigstop_zombie_fencing(base, jar, log_dir):
    run_id = create_run(base)
    log1_path = os.path.join(log_dir, "fencing-t15-worker1.log")
    count_file = os.path.join(log_dir, "fencing-t15-tool-count.jsonl")
    if os.path.exists(count_file):
        os.remove(count_file)
    # worker1 用 slowtool：慢 LLM 在返回 tool_call 前被 SIGSTOP（工具尚未发出）；
    # prefetch=1：worker1 持有初始消息未 ack 时不再接收新投递，避免 SIGSTOP 后
    # RabbitMQ 把接管重排的新消息轮询给冻结消费者而饿死 worker2。
    worker1, log1 = start_worker(jar, "slowtool",
                                 {**worker_env(3, False, concurrency=1), **mcp_env(count_file)},
                                 log1_path)
    worker2 = None
    log2 = None
    try:
        running = wait_status(base, run_id, {"running"}, timeout=30.0)
        if running.get("attempt") != 1:
            raise SystemExit(f"[fencing-e2e] T15 claim 后 attempt 应为 1：{running}")
        time.sleep(1.0)
        os.kill(worker1.pid, signal.SIGSTOP)
        worker2, log2 = start_worker(jar, "toolfast",
                                     {**worker_env(3, True), **mcp_env(count_file)},
                                     os.path.join(log_dir, "fencing-t15-worker2.log"))
        final = wait_status(base, run_id, TERMINAL, timeout=45.0)
        if final.get("status") != "succeeded":
            raise SystemExit(f"[fencing-e2e] T15 接管后未成功：{final}")
        if final.get("attempt") != 2:
            raise SystemExit(f"[fencing-e2e] T15 接管后 attempt 应为 2：{final}")
        tool_events = wait_tool_events(
            count_file,
            lambda evs: sum(1 for e in evs if e.get("event") == "start") == 1
            and sum(1 for e in evs if e.get("event") == "end") == 1)
        starts_before = sum(1 for e in tool_events if e.get("event") == "start")
        ends_before = sum(1 for e in tool_events if e.get("event") == "end")
        if starts_before != 1 or ends_before != 1:
            raise SystemExit(f"[fencing-e2e] T15 外部工具计数异常：{tool_events}")
        before = collect_events(base, run_id)
        if not before or before[-1][0] != "done":
            raise SystemExit(f"[fencing-e2e] T15 接管后事件流缺少 done：{before}")
        done_count = sum(1 for name, _, _ in before if name == "done")
        if done_count != 1:
            raise SystemExit(f"[fencing-e2e] T15 done 应恰一次：{before}")
        if not any(name == "tool_call" for name, _, _ in before):
            raise SystemExit(f"[fencing-e2e] T15 事件流缺少 tool_call：{before}")

        os.kill(worker1.pid, signal.SIGCONT)
        wait_log(log1_path, "租约丢失", timeout=20.0)
        time.sleep(1.0)
        after = collect_events(base, run_id)
        if after != before:
            raise SystemExit(f"[fencing-e2e] T15 僵尸复活后事件流变化：before={before} after={after}")
        still = get_run(base, run_id)
        if still.get("status") != "succeeded":
            raise SystemExit(f"[fencing-e2e] T15 僵尸复活后状态变化：{still}")
        after_tools = read_tool_events(count_file)
        starts_after = sum(1 for e in after_tools if e.get("event") == "start")
        ends_after = sum(1 for e in after_tools if e.get("event") == "end")
        if starts_after != 1 or ends_after != 1:
            raise SystemExit(
                f"[fencing-e2e] T15 僵尸复活后外部工具计数变化（应只 B 的 1 次）：{after_tools}")
        print(f"[fencing-e2e] T15 OK SIGSTOP 接管 + SIGCONT fencing run={run_id} "
              f"frames={len(before)} tool_starts={starts_after} tool_ends={ends_after}", flush=True)
    finally:
        if worker1.poll() is None:
            try:
                os.kill(worker1.pid, signal.SIGCONT)
            except ProcessLookupError:
                pass
            stop_worker(worker1, log1)
        if worker2 is not None:
            stop_worker(worker2, log2)


def dump_logs(paths):
    for path in paths:
        if os.path.isfile(path):
            print(f"----- {path} tail -----", flush=True)
            with open(path, "rb") as fh:
                data = fh.read()[-4000:]
            print(data.decode("utf-8", "replace"), flush=True)


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--base-url", required=True)
    ap.add_argument("--worker-jar", required=True)
    args = ap.parse_args()
    base = args.base_url.rstrip("/")
    wait_health(base)
    log_dir = os.environ.get("E2E_LOG_DIR", ".")
    try:
        t1_kill9_takeover(base, args.worker_jar, log_dir)
        t15_sigstop_zombie_fencing(base, args.worker_jar, log_dir)
    except SystemExit:
        dump_logs([
            os.path.join(log_dir, name) for name in (
                "fencing-t1-worker1.log", "fencing-t1-worker2.log",
                "fencing-t15-worker1.log", "fencing-t15-worker2.log")
        ])
        raise
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
