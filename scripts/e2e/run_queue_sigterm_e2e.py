#!/usr/bin/env python3
"""W6 真 SIGTERM drain e2e（真 MySQL + 真 RabbitMQ + 独立 worker 进程）。

流程：慢 LLM worker1 claim run → SIGTERM worker1（RUN_DRAIN_TIMEOUT_SECONDS=2）
→ worker1 在超时内退出且 run 被优雅让出为 queued（attempt 净减 1）→ worker2
以快 LLM 重新 claim 并完成 → 终态 succeeded、attempt 回到 drain 前值、usage 落库。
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
            return resp.status, (json.loads(raw) if raw else {})
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            return e.code, json.loads(raw) if raw else {}
        except Exception:
            return e.code, {}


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
    raise SystemExit(f"[sigterm-e2e] /health 未就绪：{last}")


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
    raise SystemExit(f"[sigterm-e2e] 等待状态 {wanted} 超时：{last}")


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
        proc.send_signal(signal.SIGTERM)
    try:
        rc = proc.wait(timeout=timeout)
    except subprocess.TimeoutExpired:
        proc.kill()
        rc = proc.wait(timeout=5)
    log.close()
    return rc


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--base-url", required=True)
    ap.add_argument("--worker-jar", required=True)
    ap.add_argument("--slow-model", default="slow")
    ap.add_argument("--fast-model", default="mock")
    ap.add_argument("--drain-timeout", type=int, default=2)
    args = ap.parse_args()
    base = args.base_url.rstrip("/")
    wait_health(base)
    worker_env = {"RUN_DRAIN_TIMEOUT_SECONDS": str(args.drain_timeout),
                  "RUN_WORKER_RELAY_ENABLED": "true",
                  "RUN_WORKER_MAINTENANCE_ENABLED": "true"}
    log_dir = os.environ.get("E2E_LOG_DIR", ".")
    slow_log = os.path.join(log_dir, "worker-slow.log")
    fast_log = os.path.join(log_dir, "worker-fast.log")
    worker1, log1 = start_worker(args.worker_jar, args.slow_model, worker_env, slow_log)
    worker2 = None
    try:
        thread_id = f"e2e-sigterm-{int(time.time() * 1000)}"
        code, created = request("POST", base + "/v1/runs", {
            "module": "chat", "thread_id": thread_id, "message": "W6 SIGTERM drain e2e"})
        if code != 202:
            raise SystemExit(f"[sigterm-e2e] 创建 run 失败：{code} {created}")
        run_id = created["run_id"]
        running = wait_status(base, run_id, {"running"}, timeout=30.0)
        attempt_before = running.get("attempt")
        if attempt_before != 1:
            raise SystemExit(f"[sigterm-e2e] claim 后 attempt 应为 1：{running}")
        time.sleep(1.0)  # 确保慢 LLM 调用已在途
        rc = stop_worker(worker1, log1, timeout=args.drain_timeout + 15.0)
        print(f"[sigterm-e2e] worker1 SIGTERM 退出码={rc}", flush=True)
        if rc not in (0, 143, -signal.SIGTERM):
            raise SystemExit(f"[sigterm-e2e] worker1 SIGTERM 退出码 {rc}（期望 0/143）")
        queued = wait_status(base, run_id, {"queued", "succeeded", "failed", "cancelled"}, timeout=15.0)
        if queued.get("status") != "queued":
            raise SystemExit(f"[sigterm-e2e] drain 后应让出为 queued：{queued}")
        if queued.get("attempt") != attempt_before - 1:
            raise SystemExit(f"[sigterm-e2e] 让出后 attempt 应净减 1：{queued}")

        worker2, log2 = start_worker(args.worker_jar, args.fast_model, worker_env, fast_log)
        final = wait_status(base, run_id, TERMINAL, timeout=60.0)
        if final.get("status") != "succeeded":
            raise SystemExit(f"[sigterm-e2e] 新 worker 续跑未成功：{final}")
        if final.get("attempt") != attempt_before:
            raise SystemExit(f"[sigterm-e2e] 新 worker claim 后 attempt 应回到原值：{final}")
        code, usage = request("GET", f"{base}/v1/runs/{run_id}/usage")
        if code != 200:
            raise SystemExit(f"[sigterm-e2e] usage 查询失败：{code} {usage}")
        rc2 = stop_worker(worker2, log2, timeout=15.0)
        if rc2 not in (0, 143, -signal.SIGTERM):
            raise SystemExit(f"[sigterm-e2e] worker2 SIGTERM 退出码 {rc2}（期望 0/143）")
        print(f"[sigterm-e2e] OK run={run_id} attempt={attempt_before} -> queued -> {final.get('status')}")
    except SystemExit:
        for path in (slow_log, fast_log):
            if os.path.isfile(path):
                print(f"----- {path} tail -----", flush=True)
                with open(path, "rb") as fh:
                    data = fh.read()[-4000:]
                print(data.decode("utf-8", "replace"), flush=True)
        raise
    finally:
        if worker1.poll() is None:
            stop_worker(worker1, log1)
        if worker2 is not None and worker2.poll() is None:
            stop_worker(worker2, log2)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
