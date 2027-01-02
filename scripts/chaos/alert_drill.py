#!/usr/bin/env python3
"""告警闭环演练：真实触发 Prometheus 规则 -> Alertmanager -> webhook receiver。

场景：
1. target_down：停 api1，验证 AgentBaseTargetDown firing 到达 webhook；
   启回 api1，验证恢复 inactive 且 resolved 通知到达。
2. outbox_backlog：停 RabbitMQ，创建 12 个 run 使 run_outbox_pending > 10，
   验证 AgentBaseOutboxBacklog firing；启回 RabbitMQ，验证告警恢复且 run 排空。

5xx / 延迟 / 熔断规则由 monitoring/alerts.test.yml 的 promtool 单测覆盖。

用法：
  python scripts/chaos/alert_drill.py --out D:/agent-base-evidence/monitoring/alert_drill_result.json
"""
from __future__ import annotations

import argparse
import hashlib
import hmac
import json
import os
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
        k, v = line.split("=", 1)
        k, v = k.strip(), v.strip()
        if len(v) >= 2 and v[0] == v[-1] and v[0] in ("'", '"'):
            v = v[1:-1]
        out[k] = v
    return out


def auth_headers(env: dict[str, str], user: str, json_body: bool = False) -> dict[str, str]:
    secret = env.get("MEMORY_AUTH_SECRET", "").strip()
    if not secret:
        raise RuntimeError("缺少 MEMORY_AUTH_SECRET")
    secret = secret.split(",")[0].strip()
    ts = str(int(time.time()))
    nonce = secrets.token_hex(8)
    sig = hmac.new(secret.encode("utf-8"), f"{user}\n{ts}\n{nonce}".encode("utf-8"),
                   hashlib.sha256).hexdigest()
    h = {"X-User-Id": user, "X-User-Timestamp": ts, "X-User-Nonce": nonce, "X-User-Sig": sig}
    if json_body:
        h["Content-Type"] = "application/json"
    return h


def http_json(url: str, method: str = "GET", headers: dict | None = None,
              body: dict | None = None, timeout: float = 20.0) -> tuple[int, object]:
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(url, data=data, method=method, headers=headers or {})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            try:
                return resp.status, json.loads(raw)
            except Exception:
                return resp.status, raw
    except urllib.error.HTTPError as exc:
        raw = exc.read().decode("utf-8", errors="replace")
        try:
            return exc.code, json.loads(raw)
        except Exception:
            return exc.code, raw
    except Exception as exc:
        return 0, f"{type(exc).__name__}: {exc}"


def prom_alert_state(prom: str, alertname: str) -> tuple[str | None, list[dict]]:
    st, doc = http_json(prom.rstrip("/") + "/api/v1/alerts", timeout=10)
    if st != 200 or not isinstance(doc, dict):
        return None, []
    found = []
    for a in (doc.get("data") or {}).get("alerts") or []:
        if (a.get("labels") or {}).get("alertname") == alertname:
            found.append(a)
    if not found:
        return "inactive", []
    states = {a.get("state") for a in found}
    if "firing" in states:
        return "firing", found
    if "pending" in states:
        return "pending", found
    return "inactive", found


def wait_prom_state(prom: str, alertname: str, expected: str, timeout: float) -> tuple[float, list[dict]]:
    started = time.monotonic()
    last = None
    while time.monotonic() - started < timeout:
        state, alerts = prom_alert_state(prom, alertname)
        last = state
        if state == expected:
            return round(time.monotonic() - started, 2), alerts
        time.sleep(2.0)
    raise TimeoutError(f"Prometheus alert {alertname} expected {expected}, last={last}")


def webhook_notifications(webhook: str) -> list[dict]:
    st, doc = http_json(webhook.rstrip("/") + "/notifications", timeout=10)
    if st == 200 and isinstance(doc, dict):
        return doc.get("notifications") or []
    return []


def find_notification(webhook: str, alertname: str, status: str, since_index: int = 0) -> dict | None:
    rows = webhook_notifications(webhook)[since_index:]
    for row in reversed(rows):
        if row.get("status") != status and not any(
                (a.get("labels") or {}).get("alertname") == alertname for a in row.get("alerts") or []):
            continue
        for a in row.get("alerts") or []:
            if (a.get("labels") or {}).get("alertname") == alertname:
                if a.get("status") == status or row.get("status") == status:
                    return row
    return None


def wait_webhook(webhook: str, alertname: str, status: str, timeout: float,
                 since_index: int = 0) -> tuple[float, dict]:
    started = time.monotonic()
    while time.monotonic() - started < timeout:
        row = find_notification(webhook, alertname, status, since_index)
        if row:
            return round(time.monotonic() - started, 2), row
        time.sleep(2.0)
    raise TimeoutError(f"webhook notification {alertname} {status} not received within {timeout}s")


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--compose-file", default=str(REPO_ROOT / "docker-compose.ha.yml"))
    ap.add_argument("--project", default="agent-base-ha")
    ap.add_argument("--env-file", default=str(REPO_ROOT / ".env"))
    ap.add_argument("--prometheus", default="http://127.0.0.1:19090")
    ap.add_argument("--webhook", default="http://127.0.0.1:19095")
    ap.add_argument("--api1", default="http://127.0.0.1:18001")
    ap.add_argument("--api2", default="http://127.0.0.1:18002")
    ap.add_argument("--out", default="alert_drill_result.json")
    ap.add_argument("--message", default="请只回答：OK")
    ap.add_argument("--scenario", default="", help="只跑指定场景（target_down/outbox_backlog），并与已有结果合并")
    args = ap.parse_args()

    env_file = Path(args.env_file)
    if not env_file.is_absolute():
        env_file = (REPO_ROOT / env_file).resolve()
    env = load_env(env_file)
    auth_headers(env, "drill-preflight", json_body=True)
    out_path = Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    report: dict = {"started_at": now_iso(), "scenarios": [], "ok": False}
    if args.scenario and out_path.is_file():
        try:
            previous = json.loads(out_path.read_text(encoding="utf-8"))
            if isinstance(previous, dict):
                report = previous
                report.setdefault("scenarios", [])
                report["started_at"] = report.get("started_at") or now_iso()
        except Exception:
            pass

    def save() -> None:
        report["updated_at"] = now_iso()
        report["ok"] = bool(report["scenarios"]) and all(s.get("ok") for s in report["scenarios"])
        tmp = out_path.with_suffix(out_path.suffix + ".tmp")
        tmp.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
        os.replace(tmp, out_path)

    def compose(*cmd: str, timeout: float = 120.0) -> tuple[int, str]:
        proc = subprocess.run(
            ["docker", "compose", "-p", args.project, "-f", str(args.compose_file), *cmd],
            cwd=str(REPO_ROOT), capture_output=True, text=True, timeout=timeout,
        )
        return proc.returncode, (proc.stdout + proc.stderr).strip()[:1000]

    def wait_api_ok(api: str, timeout: float = 120.0) -> float:
        started = time.monotonic()
        while time.monotonic() - started < timeout:
            st, doc = http_json(api.rstrip("/") + "/health", timeout=10)
            if st == 200 and isinstance(doc, dict) and doc.get("status") == "ok":
                return round(time.monotonic() - started, 2)
            time.sleep(2.0)
        raise TimeoutError(f"{api} health not ok within {timeout}s")

    def target_down() -> dict:
        sc = {"name": "target_down", "started_at": now_iso()}
        base_idx = len(webhook_notifications(args.webhook))
        rc, out = compose("stop", "api1")
        fire_sec, alerts = wait_prom_state(args.prometheus, "AgentBaseTargetDown", "firing", 90)
        wh_fire_sec, notif = wait_webhook(args.webhook, "AgentBaseTargetDown", "firing", 60, base_idx)
        sc.update({"stop_rc": rc, "stop_out": out, "prom_firing_seconds": fire_sec,
                   "webhook_firing_seconds": wh_fire_sec, "prom_alerts": alerts,
                   "firing_notification": notif})
        rc2, out2 = compose("start", "api1")
        recover_api_sec = wait_api_ok(args.api1, 180)
        resolved_prom_sec, _ = wait_prom_state(args.prometheus, "AgentBaseTargetDown", "inactive", 90)
        wh_res_sec, resolved = wait_webhook(args.webhook, "AgentBaseTargetDown", "resolved", 120, base_idx)
        sc.update({"start_rc": rc2, "start_out": out2, "api_recovery_seconds": recover_api_sec,
                   "prom_resolved_seconds": resolved_prom_sec,
                   "webhook_resolved_seconds": wh_res_sec,
                   "resolved_notification": resolved, "ok": True})
        return sc

    def outbox_backlog() -> dict:
        sc = {"name": "outbox_backlog", "started_at": now_iso()}
        base_idx = len(webhook_notifications(args.webhook))
        rc, out = compose("stop", "rabbitmq")
        time.sleep(3)
        run_ids = []
        run_owners = []
        apis = [args.api1, args.api2]
        users = [f"drill-u{i}" for i in range(4)]
        for i in range(12):
            api = apis[i % 2]
            user = users[i % 4]
            st, doc = http_json(api.rstrip("/") + "/v1/runs", "POST",
                                auth_headers(env, user, json_body=True),
                                {"module": "chat", "message": args.message,
                                 "thread_id": f"alert-drill-{int(time.time())}-{i}",
                                 "mode": "chat", "profile": "main"}, timeout=30)
            if st in (200, 201, 202) and isinstance(doc, dict):
                run_ids.append(doc.get("run_id"))
                run_owners.append(user)
        fire_sec, alerts = wait_prom_state(args.prometheus, "AgentBaseOutboxBacklog", "firing", 120)
        wh_fire_sec, notif = wait_webhook(args.webhook, "AgentBaseOutboxBacklog", "firing", 60, base_idx)
        sc.update({"stop_rc": rc, "stop_out": out, "created_run_ids": run_ids,
                   "prom_firing_seconds": fire_sec, "webhook_firing_seconds": wh_fire_sec,
                   "prom_alerts": alerts, "firing_notification": notif})
        rc2, out2 = compose("start", "rabbitmq")
        recover_api_sec = wait_api_ok(args.api1, 180)
        resolved_prom_sec, _ = wait_prom_state(args.prometheus, "AgentBaseOutboxBacklog", "inactive", 180)
        wh_res_sec, resolved = wait_webhook(args.webhook, "AgentBaseOutboxBacklog", "resolved", 120, base_idx)
        run_results = []
        for idx, rid in enumerate(run_ids):
            if not rid:
                continue
            owner = run_owners[idx] if idx < len(run_owners) else "drill-u0"
            deadline = time.monotonic() + 120
            status = None
            while time.monotonic() < deadline:
                st, doc = http_json(args.api1.rstrip("/") + f"/v1/runs/{rid}", "GET",
                                    auth_headers(env, owner), timeout=20)
                if st == 200 and isinstance(doc, dict):
                    status = doc.get("status")
                    if status in ("succeeded", "failed", "cancelled"):
                        break
                time.sleep(1.0)
            run_results.append({"run_id": rid, "status": status, "ok": status == "succeeded"})
        sc.update({"start_rc": rc2, "start_out": out2, "api_recovery_seconds": recover_api_sec,
                   "prom_resolved_seconds": resolved_prom_sec,
                   "webhook_resolved_seconds": wh_res_sec,
                   "resolved_notification": resolved, "runs": run_results,
                   "ok": bool(run_ids) and all(r["ok"] for r in run_results)})
        return sc

    selected = [s.strip() for s in args.scenario.split(",") if s.strip()] or ["target_down", "outbox_backlog"]
    for fn in (target_down, outbox_backlog):
        if fn.__name__ not in selected:
            continue
        try:
            sc = fn()
        except Exception as exc:
            sc = {"name": fn.__name__, "ok": False, "error": f"{type(exc).__name__}: {exc}"}
        sc["finished_at"] = now_iso()
        report["scenarios"] = [s for s in report["scenarios"] if s.get("name") != sc["name"]]
        report["scenarios"].append(sc)
        save()
        print(f"[alert-drill] {sc['name']} ok={sc.get('ok')} error={sc.get('error', '')}", flush=True)
    report["finished_at"] = now_iso()
    save()
    print(json.dumps({"ok": report["ok"], "scenarios": [
        {"name": s["name"], "ok": s.get("ok"), "error": s.get("error")} for s in report["scenarios"]]},
        ensure_ascii=False, indent=2), flush=True)
    raise SystemExit(0 if report["ok"] else 1)


if __name__ == "__main__":
    main()
