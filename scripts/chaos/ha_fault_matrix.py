#!/usr/bin/env python3
"""HA 故障矩阵：驱动 docker-compose.ha.yml 的 2 API + 2 worker 做真实故障演练。

覆盖：停 worker1、启回、停 api1、启回、重启 Redis、重启 RabbitMQ、
pause worker1 模拟进程冻结/心跳超时（验证 P0-2 陈旧 worker 自愈与 /health
不再把 stale 计入 running）。每个阶段记录真实 run 结果、恢复耗时与健康快照，
结果原子写入 JSON。

用法：
  python scripts/chaos/ha_fault_matrix.py \
      --out D:/agent-base-evidence/ha_fault_matrix_result.json
  python scripts/chaos/ha_fault_matrix.py --skip-stale --rounds 1 --out smoke.json
"""
from __future__ import annotations

import argparse
import hashlib
import hmac
import json
import os
import re
import secrets
import subprocess
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]


def now_iso() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def load_env(path: Path) -> dict[str, str]:
    out: dict[str, str] = {}
    if not path.is_file():
        return out
    for raw in path.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        key, value = key.strip(), value.strip()
        if len(value) >= 2 and value[0] == value[-1] and value[0] in ("'", '"'):
            value = value[1:-1]
        out[key] = value
    return out


def auth_headers(env: dict[str, str], user: str, json_body: bool = False) -> dict[str, str]:
    mode = env.get("AUTH_MODE", "hmac").strip().lower()
    headers: dict[str, str] = {}
    if mode in ("api_key", "api-key"):
        raw = env.get("AUTH_API_KEYS", "").strip()
        keys = []
        try:
            parsed = json.loads(raw) if raw else {}
            if isinstance(parsed, dict):
                keys = list(parsed.keys())
            elif isinstance(parsed, list):
                keys = [str(x.get("key") if isinstance(x, dict) else x) for x in parsed]
        except Exception:
            keys = [p.strip() for p in raw.split(",") if p.strip()]
        if not keys:
            raise RuntimeError("AUTH_MODE=api_key 但 AUTH_API_KEYS 为空或不可解析")
        headers["Authorization"] = f"Bearer {keys[0]}"
    else:
        secret = env.get("MEMORY_AUTH_SECRET", "").strip()
        if not secret:
            raise RuntimeError("AUTH_MODE=hmac 但缺少 MEMORY_AUTH_SECRET")
        secret = secret.split(",")[0].strip()
        ts = str(int(time.time()))
        nonce = secrets.token_hex(8)
        sig = hmac.new(secret.encode("utf-8"), f"{user}\n{ts}\n{nonce}".encode("utf-8"),
                       hashlib.sha256).hexdigest()
        headers.update({
            "X-User-Id": user, "X-User-Timestamp": ts,
            "X-User-Nonce": nonce, "X-User-Sig": sig,
        })
    if json_body:
        headers["Content-Type"] = "application/json"
    return headers


def http_call(base: str, method: str, path: str, headers: dict[str, str] | None = None,
              body: dict | None = None, timeout: float = 30.0) -> tuple[int, str]:
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(base.rstrip("/") + path, data=data, method=method,
                                 headers=headers or {})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return resp.status, resp.read().decode("utf-8", errors="replace")
    except urllib.error.HTTPError as exc:
        return exc.code, exc.read().decode("utf-8", errors="replace")
    except Exception as exc:
        return 0, f"{type(exc).__name__}: {exc}"


def get_health(api: str) -> tuple[int, dict]:
    st, raw = http_call(api, "GET", "/health", timeout=10)
    try:
        return st, json.loads(raw)
    except Exception:
        return st, {"raw": raw[:200]}


def parse_workers(doc: dict) -> tuple[int, int] | None:
    comp = (doc.get("components") or {}).get("run_workers")
    if not isinstance(comp, str):
        return None
    m = re.fullmatch(r"running:(\d+),stale:(\d+)", comp.strip())
    if not m:
        return None
    return int(m.group(1)), int(m.group(2))


def wait_api_ok(api: str, timeout: float = 120.0) -> tuple[dict, float]:
    started = time.monotonic()
    last = None
    while time.monotonic() - started < timeout:
        st, doc = get_health(api)
        last = {"http": st, "status": doc.get("status"), "components": doc.get("components")}
        if st == 200 and doc.get("status") == "ok":
            return doc, round(time.monotonic() - started, 2)
        time.sleep(2.0)
    raise TimeoutError(f"{api} health not ok within {timeout}s; last={last}")


def wait_workers(api: str, expected_running: int, timeout: float = 120.0,
                 require_stale_zero: bool = True) -> tuple[dict, float]:
    started = time.monotonic()
    last = None
    while time.monotonic() - started < timeout:
        st, doc = get_health(api)
        counts = parse_workers(doc) if st == 200 else None
        last = {"http": st, "status": doc.get("status"), "run_workers": counts}
        if counts is not None:
            running, stale = counts
            if running == expected_running and (not require_stale_zero or stale == 0):
                return doc, round(time.monotonic() - started, 2)
        time.sleep(2.0)
    raise TimeoutError(f"{api} run_workers expected running={expected_running},stale=0 within "
                       f"{timeout}s; last={last}")


def run_smoke(api: str, env: dict[str, str], user: str, thread_id: str, message: str,
              timeout: float = 120.0) -> dict:
    started = time.perf_counter()
    st, raw = http_call(api, "POST", "/v1/runs", auth_headers(env, user, json_body=True),
                        {"module": "chat", "message": message, "thread_id": thread_id,
                         "mode": "chat", "profile": "main"}, timeout=60)
    rec = {"thread_id": thread_id, "user": user, "api": api, "http": st}
    if st not in (200, 201, 202):
        rec.update({"ok": False, "status": "http_error", "error": raw[:240],
                    "latency_s": round(time.perf_counter() - started, 3)})
        return rec
    try:
        run_id = json.loads(raw).get("run_id")
    except Exception:
        run_id = None
    if not run_id:
        rec.update({"ok": False, "status": "bad_response", "error": raw[:240],
                    "latency_s": round(time.perf_counter() - started, 3)})
        return rec
    rec["run_id"] = run_id
    status = None
    last = None
    deadline = time.perf_counter() + timeout
    while time.perf_counter() < deadline:
        st2, raw2 = http_call(api, "GET", f"/v1/runs/{run_id}",
                              auth_headers(env, user), timeout=30)
        if st2 == 200:
            try:
                last = json.loads(raw2)
                status = last.get("status")
            except Exception:
                last = {"raw": raw2[:160]}
            if status in ("succeeded", "failed", "cancelled", "done", "error"):
                break
        time.sleep(0.5)
    rec["status"] = status
    rec["ok"] = status == "succeeded"
    rec["latency_s"] = round(time.perf_counter() - started, 3)
    if last and not rec["ok"]:
        rec["error"] = str(last.get("error") or last.get("error_code") or last)[:240]
    return rec


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--compose-file", default=str(REPO_ROOT / "docker-compose.ha.yml"))
    ap.add_argument("--project", default="agent-base-ha")
    ap.add_argument("--env-file", default=str(REPO_ROOT / ".env"))
    ap.add_argument("--api1", default="http://127.0.0.1:18001")
    ap.add_argument("--api2", default="http://127.0.0.1:18002")
    ap.add_argument("--out", default="ha_fault_matrix_result.json")
    ap.add_argument("--rounds", type=int, default=2, help="每个阶段至少跑几次真实 run")
    ap.add_argument("--message", default="请只回答：OK")
    ap.add_argument("--run-timeout-seconds", type=float, default=120.0)
    ap.add_argument("--stale-timeout-seconds", type=float, default=180.0)
    ap.add_argument("--skip-stale", action="store_true")
    args = ap.parse_args()

    compose_file = str(Path(args.compose_file))
    env_file = Path(args.env_file)
    if not env_file.is_absolute():
        env_file = (REPO_ROOT / env_file).resolve()
    env = load_env(env_file)
    auth_headers(env, "chaos-preflight", json_body=True)
    out_path = Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    api1, api2 = args.api1.rstrip("/"), args.api2.rstrip("/")
    report: dict = {
        "started_at": now_iso(),
        "config": {"compose_file": compose_file, "project": args.project,
                   "api1": api1, "api2": api2, "rounds": args.rounds},
        "phases": [],
        "ok": False,
    }
    seq = 0

    def save() -> None:
        report["updated_at"] = now_iso()
        report["summary"] = {
            "phases_total": len(report["phases"]),
            "phases_ok": sum(1 for p in report["phases"] if p.get("ok")),
            "runs_total": sum(len(p.get("runs", [])) for p in report["phases"]),
            "runs_ok": sum(1 for p in report["phases"] for r in p.get("runs", []) if r.get("ok")),
        }
        tmp = out_path.with_suffix(out_path.suffix + ".tmp")
        tmp.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
        os.replace(tmp, out_path)

    def compose(*cmd: str, timeout: float = 120.0) -> tuple[int, str]:
        proc = subprocess.run(
            ["docker", "compose", "-p", args.project, "-f", compose_file, *cmd],
            cwd=str(REPO_ROOT), capture_output=True, text=True, timeout=timeout,
        )
        return proc.returncode, (proc.stdout + proc.stderr).strip()[:1000]

    def ops_workers(api: str) -> list[dict]:
        st, raw = http_call(api, "GET", "/v1/ops/status", auth_headers(env, "chaos-ops"), timeout=15)
        if st != 200:
            raise RuntimeError(f"/v1/ops/status -> {st}: {raw[:200]}")
        doc = json.loads(raw)
        workers = doc.get("workers")
        if workers is None and isinstance(doc.get("body"), dict):
            workers = doc["body"].get("workers")
        if workers is None:
            workers = []
        return workers

    def do_runs(apis: list[str], phase_name: str, count: int) -> list[dict]:
        nonlocal seq
        runs = []
        for i in range(count):
            api = apis[i % len(apis)]
            seq += 1
            user = f"chaos-u{seq % 4}"
            thread_id = f"chaos-{phase_name}-{int(time.time())}-{seq}"
            rec = run_smoke(api, env, user, thread_id, args.message, args.run_timeout_seconds)
            runs.append(rec)
        return runs

    def run_phase(name: str, fn) -> dict:
        phase = {"name": name, "started_at": now_iso(), "ok": False, "runs": []}
        print(f"[chaos] phase start: {name}", flush=True)
        try:
            detail = fn(phase) or {}
            phase.update(detail)
            if "ok" not in detail:
                phase["ok"] = all(r.get("ok") for r in phase.get("runs", []))
        except Exception as exc:
            phase["ok"] = False
            phase["error"] = f"{type(exc).__name__}: {exc}"
            print(f"[chaos] phase FAILED: {name}: {phase['error']}", flush=True)
        phase["finished_at"] = now_iso()
        report["phases"].append(phase)
        save()
        print(f"[chaos] phase done: {name} ok={phase['ok']} "
              f"runs={len(phase.get('runs', []))}", flush=True)
        return phase

    def initial(phase: dict) -> dict:
        h1, t1 = wait_api_ok(api1, 180)
        h2, t2 = wait_api_ok(api2, 180)
        wait_workers(api1, 2, 120)
        wait_workers(api2, 2, 120)
        runs = do_runs([api1, api2], phase["name"], args.rounds)
        phase["runs"] = runs
        return {"health_api1": h1, "health_api2": h2, "recovery_seconds": {"api1": t1, "api2": t2},
                "ok": all(r["ok"] for r in runs)}

    def stop_worker1(phase: dict) -> dict:
        started = time.monotonic()
        rc, out = compose("stop", "worker1")
        wait_workers(api1, 1, 90)
        h2, _ = wait_api_ok(api2, 90)
        runs = do_runs([api1, api2], phase["name"], args.rounds)
        phase["runs"] = runs
        return {"compose_rc": rc, "compose_out": out,
                "recovery_seconds": round(time.monotonic() - started, 2),
                "health_api2": h2, "ok": all(r["ok"] for r in runs)}

    def start_worker1(phase: dict) -> dict:
        started = time.monotonic()
        rc, out = compose("start", "worker1")
        wait_workers(api1, 2, 120)
        runs = do_runs([api1, api2], phase["name"], max(1, args.rounds - 1))
        phase["runs"] = runs
        return {"compose_rc": rc, "compose_out": out,
                "recovery_seconds": round(time.monotonic() - started, 2),
                "ok": all(r["ok"] for r in runs)}

    def stop_api1(phase: dict) -> dict:
        started = time.monotonic()
        rc, out = compose("stop", "api1")
        wait_api_ok(api2, 90)
        runs = do_runs([api2, api2], phase["name"], args.rounds)
        rc2, out2 = compose("start", "api1")
        h1, t1 = wait_api_ok(api1, 180)
        wait_workers(api1, 2, 120)
        runs2 = do_runs([api1], phase["name"] + "-restored", 1)
        phase["runs"] = runs + runs2
        return {"compose_stop_rc": rc, "compose_stop_out": out,
                "compose_start_rc": rc2, "compose_start_out": out2,
                "recovery_seconds": round(time.monotonic() - started, 2),
                "api1_recovery_seconds": t1, "health_api1": h1,
                "ok": all(r["ok"] for r in phase["runs"])}

    def restart_redis(phase: dict) -> dict:
        started = time.monotonic()
        rc, out = compose("restart", "redis")
        wait_api_ok(api1, 120)
        wait_api_ok(api2, 120)
        runs = do_runs([api1, api2], phase["name"], args.rounds)
        phase["runs"] = runs
        return {"compose_rc": rc, "compose_out": out,
                "recovery_seconds": round(time.monotonic() - started, 2),
                "ok": all(r["ok"] for r in runs)}

    def restart_rabbitmq(phase: dict) -> dict:
        started = time.monotonic()
        rc, out = compose("restart", "rabbitmq")
        h1, _ = wait_api_ok(api1, 180)
        h2, _ = wait_api_ok(api2, 180)
        time.sleep(5)
        runs = do_runs([api1, api2], phase["name"], args.rounds)
        phase["runs"] = runs
        return {"compose_rc": rc, "compose_out": out,
                "recovery_seconds": round(time.monotonic() - started, 2),
                "health_api1": h1, "health_api2": h2,
                "ok": all(r["ok"] for r in runs)}

    def pause_worker1_stale(phase: dict) -> dict:
        before = ops_workers(api1)
        running_ids = [w.get("instance_id") for w in before
                       if w.get("status") == "running" and not w.get("stale")]
        if len(running_ids) < 2:
            raise RuntimeError(f"expected 2 active workers before pause, got {running_ids}")
        paused_at = time.monotonic()
        rc, out = compose("pause", "worker1")
        try:
            # 先等待维护线程把陈旧行标 stopped：/health 必须变成 running:1,stale:0。
            h, _ = wait_workers(api1, 1, args.stale_timeout_seconds, require_stale_zero=True)
            after = ops_workers(api1)
            stopped_ids = [w.get("instance_id") for w in after
                           if w.get("instance_id") in running_ids and w.get("status") == "stopped"]
            if not stopped_ids:
                raise TimeoutError(f"stale worker row not marked stopped; workers={after}")
            stale_seconds = round(time.monotonic() - paused_at, 2)
            phase["stale_cleanup_seconds"] = stale_seconds
            phase["stale_worker_ids"] = stopped_ids
            phase["health_after_cleanup"] = h
            phase["workers_after_cleanup"] = after
        finally:
            compose("unpause", "worker1")
        wait_workers(api1, 2, 120)
        wait_api_ok(api1, 120)
        runs = do_runs([api1, api2], phase["name"], max(1, args.rounds - 1))
        phase["runs"] = runs
        return {"compose_rc": rc, "compose_out": out,
                "recovery_seconds": round(time.monotonic() - paused_at, 2),
                "ok": all(r["ok"] for r in runs)}

    def final_health(phase: dict) -> dict:
        h1, _ = wait_api_ok(api1, 120)
        h2, _ = wait_api_ok(api2, 120)
        w = ops_workers(api1)
        phase["health_api1"] = h1
        phase["health_api2"] = h2
        phase["workers"] = w
        active = [x for x in w if x.get("status") == "running" and not x.get("stale")]
        return {"ok": len(active) == 2}

    try:
        run_phase("initial_both_workers", initial)
        run_phase("stop_worker1", stop_worker1)
        run_phase("start_worker1", start_worker1)
        run_phase("stop_api1", stop_api1)
        run_phase("restart_redis", restart_redis)
        run_phase("restart_rabbitmq", restart_rabbitmq)
        if not args.skip_stale:
            run_phase("pause_worker1_stale_cleanup", pause_worker1_stale)
        run_phase("final_health", final_health)
    finally:
        report["finished_at"] = now_iso()
        report["ok"] = bool(report["phases"]) and all(p.get("ok") for p in report["phases"])
        save()
        print(json.dumps(report["summary"], ensure_ascii=False, indent=2), flush=True)
    raise SystemExit(0 if report["ok"] else 1)


if __name__ == "__main__":
    main()
