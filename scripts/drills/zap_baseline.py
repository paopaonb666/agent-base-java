#!/usr/bin/env python3
"""P0-7 本地 DAST：OWASP ZAP baseline 扫描本地运行栈（soak 完成后执行）。

默认目标 http://host.docker.internal:18001（HA api1 映射到宿主 127.0.0.1:18001）。
证据写入 gap-closure/zap-baseline.{json,html,md} 与 zap-baseline-summary.json；
若 ZAP 镜像不可用/拉取失败，写出 zap-blocked.json 并退出 2（不伪造扫描结果，
此时由 scripts/drills/authz_dast.py 提供本地等价 DAST 证据）。
"""

from __future__ import annotations

import argparse
import json
import pathlib
import shutil
import subprocess
import time
from datetime import datetime, timezone

IMAGES = ["zaproxy/zap-stable:latest", "ghcr.io/zaproxy/zaproxy:stable"]


def now_iso() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def run(cmd: list[str], timeout: int) -> tuple[int, str]:
    try:
        proc = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8",
                              errors="replace", timeout=timeout)
        return proc.returncode, (proc.stderr or proc.stdout)[-1500:]
    except subprocess.TimeoutExpired:
        return 124, f"timeout after {timeout}s"


def ensure_image() -> tuple[str | None, str]:
    for image in IMAGES:
        rc, _ = run(["docker", "image", "inspect", image], 30)
        if rc == 0:
            return image, "present"
        rc, err = run(["docker", "pull", image], 300)
        if rc == 0:
            return image, "pulled"
        last = f"{image}: {err}"
    return None, last if IMAGES else "no_image"


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--target", default="http://host.docker.internal:18001")
    ap.add_argument("--out-dir", default="D:/agent-base-evidence/gap-closure")
    ap.add_argument("--minutes", type=int, default=2)
    args = ap.parse_args()

    out_dir = pathlib.Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    summary_path = out_dir / "zap-baseline-summary.json"
    blocked_path = out_dir / "zap-blocked.json"
    started = time.time()
    summary: dict = {
        "drill": "zap-baseline",
        "started_at": now_iso(),
        "target": args.target,
        "status": "failed",
    }
    if shutil.which("docker") is None:
        summary["blocked_reason"] = "docker_cli_unavailable"
        blocked_path.write_text(json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(json.dumps(summary, ensure_ascii=False, indent=2))
        return 2
    image, note = ensure_image()
    summary["image"] = image
    summary["image_note"] = note
    if image is None:
        summary["blocked_reason"] = f"zap_image_unavailable: {note}"
        blocked_path.write_text(json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(json.dumps(summary, ensure_ascii=False, indent=2))
        return 2

    cmd = [
        "docker", "run", "--rm",
        "-v", f"{out_dir.resolve().as_posix()}:/zap/wrk:rw",
        image,
        "zap-baseline.py", "-t", args.target,
        "-J", "zap-baseline.json",
        "-r", "zap-baseline.html",
        "-w", "zap-baseline.md",
        "-m", str(args.minutes),
        "-T", "120",
        "-I",
    ]
    rc, err = run(cmd, timeout=900)
    summary["zap_rc"] = rc
    summary["zap_error"] = err
    report = out_dir / "zap-baseline.json"
    if report.is_file():
        try:
            doc = json.loads(report.read_text(encoding="utf-8", errors="replace"))
            site = (doc.get("site") or [{}])[0]
            alerts = site.get("alerts") or []
            counts = {"high": 0, "medium": 0, "low": 0, "informational": 0}
            for alert in alerts:
                risk = str(alert.get("riskdesc") or "").split(" ")[0].lower()
                key = {"high": "high", "medium": "medium", "low": "low"}.get(risk, "informational")
                counts[key] += 1
            summary["alert_counts"] = counts
            summary["alerts"] = [
                {"name": a.get("name"), "risk": a.get("riskdesc"), "confidence": a.get("confidence"),
                 "count": a.get("count"), "cweid": a.get("cweid")}
                for a in alerts
            ][:100]
            summary["status"] = "passed"
        except Exception as exc:
            summary["parse_error"] = str(exc)
    else:
        summary["blocked_reason"] = "zap report missing（容器可能启动失败或目标不可达）"
    summary["elapsed_seconds"] = round(time.time() - started, 1)
    summary["finished_at"] = now_iso()
    summary_path.write_text(json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({
        "status": summary["status"],
        "zap_rc": summary.get("zap_rc"),
        "alert_counts": summary.get("alert_counts"),
        "blocked_reason": summary.get("blocked_reason"),
        "summary": str(summary_path),
    }, ensure_ascii=False, indent=2))
    return 0 if summary["status"] == "passed" else 1


if __name__ == "__main__":
    raise SystemExit(main())
