#!/usr/bin/env python3
"""HA 长稳 soak：真实 run 链路 + /health + /metrics + Docker 资源曲线。

默认面向 docker-compose.ha.yml 的两个 API（18001/18002），每 10 分钟跑一次
chat run，每 30 秒采样健康/指标，每 60 秒采样容器内存；持续 24 小时，结果
原子写入 JSON（进程中断时保留已完成样本，completed=false 可诚实区分）。

用法：
  python scripts/perf/ha_soak.py --duration-hours 24 \
      --out D:/agent-base-evidence/soak_24h_result.json
  python scripts/perf/ha_soak.py --duration-seconds 60 --run-interval-seconds 15 \
      --out D:/agent-base-evidence/soak_smoke.json
"""
from __future__ import annotations

import argparse
import hashlib
import hmac
import json
import os
import re
import secrets
import statistics
import subprocess
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone
from pathlib import Path


def now_iso() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def load_env(path: str) -> dict[str, str]:
    out: dict[str, str] = {}
    p = Path(path)
    if not p.is_file():
        return out
    for raw in p.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        key = key.strip()
        value = value.strip()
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
                for item in parsed:
                    if isinstance(item, str):
                        keys.append(item)
                    elif isinstance(item, dict) and item.get("key"):
                        keys.append(str(item["key"]))
        except Exception:
            keys = [part.strip() for part in raw.split(",") if part.strip()]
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
            "X-User-Id": user,
            "X-User-Timestamp": ts,
            "X-User-Nonce": nonce,
            "X-User-Sig": sig,
        })
    if json_body:
        headers["Content-Type"] = "application/json"
    return headers


def http_call(base: str, method: str, path: str, headers: dict[str, str] | None = None,
              body: dict | None = None, timeout: float = 30.0) -> tuple[int, str, float]:
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(base.rstrip("/") + path, data=data, method=method,
                                 headers=headers or {})
    started = time.perf_counter()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return resp.status, resp.read().decode("utf-8", errors="replace"), (time.perf_counter() - started) * 1000
    except urllib.error.HTTPError as exc:
        return exc.code, exc.read().decode("utf-8", errors="replace"), (time.perf_counter() - started) * 1000
    except Exception as exc:
        return 0, f"{type(exc).__name__}: {exc}", (time.perf_counter() - started) * 1000


def parse_metrics(text: str) -> dict[str, float]:
    """只保留 soak 关注的连接池/队列/HTTP 5xx 指标，避免 JSON 膨胀。"""
    out: dict[str, float] = {}
    wanted_prefixes = ("mysql_pool_", "run_outbox_", "run_lease_", "run_relay_",
                       "run_maintenance_", "run_consumer_", "run_drain_")
    for line in text.splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        try:
            name_part, value_part = line.rsplit(" ", 1)
            value = float(value_part)
        except ValueError:
            continue
        if name_part.startswith(wanted_prefixes):
            out[name_part] = value
        elif name_part.startswith("http_requests_total{") and 'status="5' in name_part:
            out["http_5xx_total"] = out.get("http_5xx_total", 0.0) + value
        elif name_part.startswith("http_requests_total{"):
            out["http_requests_total"] = out.get("http_requests_total", 0.0) + value
    return out


def parse_size(text: str) -> int | None:
    m = re.match(r"\s*([0-9.]+)\s*([A-Za-z]+)", text or "")
    if not m:
        return None
    num = float(m.group(1))
    unit = m.group(2).lower()
    factors = {
        "b": 1, "kb": 1000, "mb": 1000 ** 2, "gb": 1000 ** 3,
        "kib": 1024, "mib": 1024 ** 2, "gib": 1024 ** 3,
    }
    factor = factors.get(unit)
    return int(num * factor) if factor else None


def sample_resources(project: str) -> list[dict]:
    try:
        proc = subprocess.run(
            ["docker", "stats", "--no-stream", "--format", "{{json .}}"],
            capture_output=True, text=True, timeout=30,
        )
    except Exception as exc:
        return [{"error": f"{type(exc).__name__}: {exc}"}]
    if proc.returncode != 0:
        return [{"error": (proc.stderr or proc.stdout).strip()[:200]}]
    rows = []
    for line in proc.stdout.splitlines():
        line = line.strip()
        if not line:
            continue
        try:
            item = json.loads(line)
        except Exception:
            continue
        name = str(item.get("Name", ""))
        if project and project not in name:
            continue
        mem_usage = str(item.get("MemUsage", ""))
        used = mem_usage.split("/")[0].strip() if "/" in mem_usage else mem_usage
        limit = mem_usage.split("/")[1].strip() if "/" in mem_usage else ""
        try:
            cpu = float(str(item.get("CPUPerc", "0%")).rstrip("%"))
        except ValueError:
            cpu = None
        rows.append({
            "name": name,
            "mem_used_bytes": parse_size(used),
            "mem_limit_bytes": parse_size(limit),
            "cpu_percent": cpu,
            "net_io": item.get("NetIO"),
            "block_io": item.get("BlockIO"),
            "pids": item.get("PIDs"),
        })
    return sorted(rows, key=lambda r: str(r.get("name")))


def run_one(api: str, env: dict[str, str], user: str, thread_id: str, message: str,
            run_timeout: float) -> dict:
    started = time.perf_counter()
    started_at = now_iso()
    st, raw, post_ms = http_call(api, "POST", "/v1/runs",
                                 auth_headers(env, user, json_body=True),
                                 {"module": "chat", "message": message, "thread_id": thread_id,
                                  "mode": "chat", "profile": "main"},
                                 timeout=60)
    rec = {
        "thread_id": thread_id, "user": user, "api": api, "started_at": started_at,
        "http": st, "post_ms": round(post_ms, 2),
    }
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
    deadline = time.perf_counter() + run_timeout
    while time.perf_counter() < deadline:
        st2, raw2, _ = http_call(api, "GET", f"/v1/runs/{run_id}",
                                 auth_headers(env, user), timeout=30)
        if st2 == 200:
            try:
                doc = json.loads(raw2)
                status = doc.get("status")
                last = doc
            except Exception:
                last = {"raw": raw2[:160]}
            if status in ("succeeded", "failed", "cancelled", "done", "error"):
                break
        time.sleep(0.5)
    rec["status"] = status
    rec["ok"] = status == "succeeded"
    rec["latency_s"] = round(time.perf_counter() - started, 3)
    rec["finished_at"] = now_iso()
    if last and not rec["ok"]:
        rec["error"] = str(last.get("error") or last.get("error_code") or last)[:240]
    return rec


def pct(values: list[float], p: float) -> float | None:
    if not values:
        return None
    vals = sorted(values)
    idx = max(0, min(len(vals) - 1, int(round((len(vals) - 1) * p))))
    return round(vals[idx], 3)


def summarize(result: dict) -> dict:
    runs = result["runs"]
    ok_runs = [r for r in runs if r.get("ok")]
    lat = [r["latency_s"] for r in ok_runs if isinstance(r.get("latency_s"), (int, float))]
    health = result["health"]
    health_ok = [h for h in health if h.get("http") == 200 and h.get("status") == "ok"]
    per_api: dict[str, dict] = {}
    for api in result["config"]["apis"]:
        rows = [r for r in runs if r.get("api") == api]
        good = [r for r in rows if r.get("ok")]
        per_api[api] = {
            "total": len(rows), "ok": len(good),
            "success_rate": round(len(good) / len(rows), 4) if rows else None,
        }
    resources = result["resources"]
    latest = resources[-1]["containers"] if resources and isinstance(resources[-1].get("containers"), list) else []
    mem_peaks: dict[str, int] = {}
    for sample in resources:
        for c in sample.get("containers", []) or []:
            if not isinstance(c, dict) or not c.get("name") or c.get("mem_used_bytes") is None:
                continue
            name = c["name"]
            mem_peaks[name] = max(mem_peaks.get(name, 0), int(c["mem_used_bytes"]))
    latest_metrics = result["health"][-1].get("metrics") if result["health"] else None
    return {
        "runs_total": len(runs),
        "runs_ok": len(ok_runs),
        "runs_error": len(runs) - len(ok_runs),
        "run_success_rate": round(len(ok_runs) / len(runs), 4) if runs else None,
        "run_p50_s": pct(lat, 0.5),
        "run_p95_s": pct(lat, 0.95),
        "run_max_s": round(max(lat), 3) if lat else None,
        "per_api": per_api,
        "health_samples": len(health),
        "health_ok": len(health_ok),
        "availability": round(len(health_ok) / len(health), 4) if health else None,
        "latest_health": health[-1] if health else None,
        "latest_metrics": latest_metrics,
        "latest_resources": latest,
        "resource_mem_peak_bytes": mem_peaks,
        "events": result.get("events", []),
    }


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--api", action="append", default=None,
                    help="可重复；默认 http://127.0.0.1:18001 与 18002")
    ap.add_argument("--env-file", default=".env")
    ap.add_argument("--out", default="soak_24h_result.json")
    ap.add_argument("--duration-hours", type=float, default=24.0)
    ap.add_argument("--duration-seconds", type=float, default=None,
                    help="短时演练覆盖 duration-hours")
    ap.add_argument("--run-interval-seconds", type=float, default=600.0)
    ap.add_argument("--health-interval-seconds", type=float, default=30.0)
    ap.add_argument("--resource-interval-seconds", type=float, default=60.0)
    ap.add_argument("--run-timeout-seconds", type=float, default=120.0)
    ap.add_argument("--max-runs", type=int, default=0)
    ap.add_argument("--docker-project", default="agent-base-ha")
    ap.add_argument("--no-resources", action="store_true")
    ap.add_argument("--stop-file", default="")
    ap.add_argument("--message", default="请只回答：OK")
    args = ap.parse_args()

    apis = args.api or ["http://127.0.0.1:18001", "http://127.0.0.1:18002"]
    env = load_env(args.env_file)
    # Fail fast if credentials are missing, before creating the output file.
    auth_headers(env, "soak-preflight", json_body=True)
    metrics_token = env.get("METRICS_TOKEN", "").strip()
    metrics_headers = {"Authorization": f"Bearer {metrics_token}"} if metrics_token else {}

    duration = args.duration_seconds if args.duration_seconds is not None else args.duration_hours * 3600.0
    out_path = Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    result: dict = {
        "started_at": now_iso(),
        "completed": False,
        "planned_duration_seconds": duration,
        "config": {
            "apis": apis,
            "run_interval_seconds": args.run_interval_seconds,
            "health_interval_seconds": args.health_interval_seconds,
            "resource_interval_seconds": args.resource_interval_seconds,
            "docker_project": args.docker_project,
            "env_file": args.env_file,
        },
        "runs": [],
        "health": [],
        "resources": [],
        "events": [],
    }

    def save() -> None:
        result["updated_at"] = now_iso()
        result["summary"] = summarize(result)
        tmp = out_path.with_suffix(out_path.suffix + ".tmp")
        tmp.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
        os.replace(tmp, out_path)

    started_mono = time.monotonic()
    end_mono = started_mono + duration
    next_health = started_mono
    next_run = started_mono
    next_resource = started_mono
    users = ["soak-u0", "soak-u1", "soak-u2", "soak-u3"]
    run_idx = 0
    health_idx = 0
    last_status = None
    save()
    print(f"[soak] started at {result['started_at']} duration={duration:.0f}s out={out_path}", flush=True)

    try:
        while True:
            now = time.monotonic()
            if now >= end_mono:
                break
            if args.stop_file and Path(args.stop_file).exists():
                result["events"].append({"at": now_iso(), "event": "stopped_by_file",
                                         "file": args.stop_file})
                break

            if now >= next_health:
                api = apis[health_idx % len(apis)]
                health_idx += 1
                st, raw, ms = http_call(api, "GET", "/health", timeout=15)
                doc: dict = {}
                try:
                    doc = json.loads(raw)
                except Exception:
                    doc = {"raw": raw[:200]}
                status = doc.get("status")
                metrics = {}
                mst, mraw, _ = http_call(api, "GET", "/metrics", headers=metrics_headers, timeout=15)
                if mst == 200:
                    metrics = parse_metrics(mraw)
                else:
                    metrics = {"error_http": mst}
                result["health"].append({
                    "at": now_iso(), "api": api, "http": st, "status": status,
                    "latency_ms": round(ms, 2), "components": doc.get("components", {}),
                    "metrics": metrics,
                })
                if status != last_status:
                    result["events"].append({"at": now_iso(), "event": "health_status",
                                             "from": last_status, "to": status, "api": api})
                    print(f"[soak] {now_iso()} health {api} -> {status}", flush=True)
                    last_status = status
                save()
                next_health = max(now + 0.1, next_health + args.health_interval_seconds)

            now = time.monotonic()
            if now >= next_run and (args.max_runs <= 0 or run_idx < args.max_runs):
                api = apis[run_idx % len(apis)]
                user = users[run_idx % len(users)]
                rec = run_one(api, env, user, f"soak-{int(time.time())}-{run_idx}",
                              args.message, args.run_timeout_seconds)
                rec["index"] = run_idx
                result["runs"].append(rec)
                print(f"[soak] {now_iso()} run#{run_idx} api={api} status={rec.get('status')} "
                      f"ok={rec.get('ok')} latency={rec.get('latency_s')}s", flush=True)
                run_idx += 1
                save()
                next_run = max(time.monotonic() + 0.1, next_run + args.run_interval_seconds)

            now = time.monotonic()
            if (not args.no_resources) and now >= next_resource:
                containers = sample_resources(args.docker_project)
                result["resources"].append({
                    "at": now_iso(),
                    "containers": containers,
                })
                save()
                next_resource = max(now + 0.1, next_resource + args.resource_interval_seconds)

            now = time.monotonic()
            due = min(next_health, next_resource if not args.no_resources else next_health)
            if args.max_runs <= 0 or run_idx < args.max_runs:
                due = min(due, next_run)
            sleep_for = min(2.0, max(0.1, min(end_mono - now, due - now)))
            time.sleep(sleep_for)

        result["completed"] = True
    finally:
        result["finished_at"] = now_iso()
        result["elapsed_seconds"] = round(time.monotonic() - started_mono, 3)
        save()
        print(json.dumps(result["summary"], ensure_ascii=False, indent=2), flush=True)


if __name__ == "__main__":
    main()
