#!/usr/bin/env python3
"""P0-8 Prometheus 保留/持久化检查（只读）。

读取 monitoring/docker-compose.monitoring.yml、monitoring/prometheus.yml 与
运行中容器的 docker inspect（若可用），记录当前保留期/数据卷/健康检查/
缺口（长期 TSDB/远程写、日志聚合、追踪属 P2 平台决策）。

用法：
  python scripts/drills/prometheus_retention_check.py \
    --out D:/agent-base-evidence/gap-closure/prometheus-retention-check.json
"""

from __future__ import annotations

import argparse
import json
import pathlib
import re
import subprocess
from datetime import datetime, timezone

REPO_ROOT = pathlib.Path(__file__).resolve().parents[2]


def now_iso() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--out", default="D:/agent-base-evidence/gap-closure/prometheus-retention-check.json")
    ap.add_argument("--container", default="agent-base-monitoring-prometheus-1")
    args = ap.parse_args()

    compose_path = REPO_ROOT / "monitoring" / "docker-compose.monitoring.yml"
    prom_path = REPO_ROOT / "monitoring" / "prometheus.yml"
    compose = compose_path.read_text(encoding="utf-8", errors="replace")
    prom = prom_path.read_text(encoding="utf-8", errors="replace")

    retention_match = re.search(r"--storage\.tsdb\.retention\.time=([^\s\"']+)", compose)
    retention = retention_match.group(1) if retention_match else None
    volume_match = re.search(r"- prometheus_data:/prometheus", compose)
    volume_declared = bool(re.search(r"^volumes:\s*$", compose, re.M)) and "prometheus_data:" in compose
    scrape_targets = re.findall(r"targets:\s*\[([^\]]+)\]", prom)
    report: dict = {
        "drill": "prometheus-retention-check",
        "checked_at": now_iso(),
        "config": {
            "compose_file": "monitoring/docker-compose.monitoring.yml",
            "prometheus_config": "monitoring/prometheus.yml",
            "retention_time": retention,
            "data_volume_mounted": bool(volume_match),
            "named_volume_declared": volume_declared,
            "restart_policy": "unless-stopped" if "restart: unless-stopped" in compose else None,
            "healthcheck_present": "healthcheck:" in compose,
            "scrape_targets": scrape_targets,
            "remote_write_configured": "remote_write" in prom,
            "alerting_configured": "alertmanagers" in prom,
        },
        "runtime": {},
        "assessment": {},
        "gaps": [],
        "status": "passed",
    }

    try:
        proc = subprocess.run(["docker", "inspect", args.container], capture_output=True, text=True,
                              encoding="utf-8", errors="replace", timeout=30)
        if proc.returncode == 0:
            info = json.loads(proc.stdout)[0]
            mounts = [{"type": m.get("Type"), "destination": m.get("Destination"),
                       "name": m.get("Name"), "rw": m.get("RW")} for m in info.get("Mounts") or []]
            report["runtime"] = {
                "container": args.container,
                "running": bool((info.get("State") or {}).get("Running")),
                "cmd": info.get("Config", {}).get("Cmd") or [],
                "mounts": mounts,
                "restart_policy": (info.get("HostConfig") or {}).get("RestartPolicy", {}).get("Name"),
            }
        else:
            report["runtime"] = {"container": args.container, "inspect_error": proc.stderr.strip()[:200]}
    except Exception as exc:
        report["runtime"] = {"container": args.container, "inspect_error": str(exc)[:200]}

    checks = {
        "retention_configured": retention is not None,
        "volume_persisted": bool(volume_match) and volume_declared,
        "restart_policy_present": "restart: unless-stopped" in compose,
        "healthcheck_present": "healthcheck:" in compose,
        "alertmanager_wired": "alertmanagers" in prom,
    }
    report["assessment"] = checks
    if not all(checks.values()):
        report["status"] = "failed"
    report["gaps"] = [
        "无 remote_write / 长期 TSDB（15d 本地保留；长期保留需平台决策与远程存储）",
        "无日志聚合/OpenTelemetry 分布式追踪（P2 平台决策）",
        "Prometheus 数据卷无独立备份/快照演练（依赖宿主 Docker volume）",
    ]
    out_path = pathlib.Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({
        "status": report["status"],
        "retention_time": retention,
        "checks": checks,
        "gaps": len(report["gaps"]),
        "out": str(out_path),
    }, ensure_ascii=False, indent=2))
    return 0 if report["status"] == "passed" else 1


if __name__ == "__main__":
    raise SystemExit(main())
