#!/usr/bin/env python3
"""OSV 依赖漏洞门（W6）：扫描 CycloneDX SBOM，仅 HIGH/CRITICAL 非 0。

用法：
  python scripts/release/osv_gate.py [--osv-bin osv-scanner] [bom.json ...]
默认扫描 agent-base/target/bom.json 与 agent-base-memory/target/bom.json；
osv-scanner 以 `osv-scanner scan --sbom=<path> --format json`（v2）调用，
兼容 v1 `osv-scanner --sbom=<path> --format json` 回退。
只依赖 Python 3 标准库。
"""
from __future__ import annotations

import argparse
import json
import math
import shutil
import subprocess
import sys
from pathlib import Path

DEFAULT_BOMS = [
    "agent-base/target/bom.json",
    "agent-base-memory/target/bom.json",
]


def cvss3_base(vector: str) -> float | None:
    """按 CVSS v3.x 规范计算 base score；无法解析返回 None。"""
    if not vector.startswith("CVSS:3"):
        return None
    metrics = {}
    for part in vector.split("/")[1:]:
        if ":" in part:
            k, v = part.split(":", 1)
            metrics[k] = v
    try:
        av = {"N": 0.85, "A": 0.62, "L": 0.55, "P": 0.2}[metrics["AV"]]
        ac = {"L": 0.77, "H": 0.44}[metrics["AC"]]
        ui = {"N": 0.85, "R": 0.62}[metrics["UI"]]
        scope_changed = metrics["S"] == "C"
        pr = ({"N": 0.85, "L": 0.68, "H": 0.50} if scope_changed
              else {"N": 0.85, "L": 0.62, "H": 0.27})[metrics["PR"]]
        cia = {"N": 0.0, "L": 0.22, "H": 0.56}
        c, i, a = cia[metrics["C"]], cia[metrics["I"]], cia[metrics["A"]]
        iss = 1 - (1 - c) * (1 - i) * (1 - a)
        if scope_changed:
            impact = 7.52 * (iss - 0.029) - 3.25 * (iss - 0.02) ** 15
        else:
            impact = 6.42 * iss
        exploitability = 8.22 * av * ac * pr * ui
        if impact <= 0:
            return 0.0
        raw = min((1.08 if scope_changed else 1.0) * (impact + exploitability), 10.0)
        return math.ceil(raw * 10) / 10
    except KeyError:
        return None


def severity_of(vuln: dict) -> tuple[str, float | None]:
    """返回 (级别, CVSS 分数)；优先 database_specific.severity，其次 CVSS 向量。"""
    db = vuln.get("database_specific") or {}
    label = str(db.get("severity") or "").upper()
    score = None
    for sev in vuln.get("severity") or []:
        s = str(sev.get("score") or "")
        stype = str(sev.get("type") or "")
        if s.replace(".", "", 1).isdigit():
            score = max(score or 0.0, float(s))
        elif stype.startswith("CVSS_V3") or s.startswith("CVSS:3"):
            v = cvss3_base(s)
            if v is not None:
                score = max(score or 0.0, v)
    if score is not None:
        if score >= 9.0:
            return "CRITICAL", score
        if score >= 7.0:
            return "HIGH", score
        if score >= 4.0:
            return "MEDIUM", score
        return "LOW", score
    if label in ("HIGH", "CRITICAL", "MEDIUM", "LOW"):
        return label, None
    return "UNKNOWN", None


def run_osv(osv_bin: str, bom: str) -> dict:
    attempts = [
        [osv_bin, "scan", f"--sbom={bom}", "--format=json"],
        [osv_bin, f"--sbom={bom}", "--format=json"],
    ]
    last_err = ""
    for cmd in attempts:
        try:
            proc = subprocess.run(cmd, capture_output=True, text=True, timeout=600)
        except FileNotFoundError:
            raise SystemExit(f"[osv-gate] 找不到 osv-scanner：{osv_bin}")
        if proc.returncode in (0, 1) and proc.stdout.strip():
            try:
                return json.loads(proc.stdout)
            except json.JSONDecodeError as exc:
                last_err = f"invalid JSON: {exc}"
                continue
        last_err = f"rc={proc.returncode} stderr={proc.stderr.strip()[:500]}"
    raise SystemExit(f"[osv-gate] osv-scanner 执行失败（{bom}）：{last_err}")


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--osv-bin", default="osv-scanner")
    ap.add_argument("boms", nargs="*")
    args = ap.parse_args()
    osv_bin = args.osv_bin
    if shutil.which(osv_bin) is None and not Path(osv_bin).is_file():
        print(f"[osv-gate] 找不到 osv-scanner：{osv_bin}", file=sys.stderr)
        return 2
    boms = args.boms or DEFAULT_BOMS
    blocking: list[str] = []
    total = 0
    for bom in boms:
        if not Path(bom).is_file():
            print(f"[osv-gate] 缺少 SBOM：{bom}（先 mvn package 生成 CycloneDX bom.json）",
                  file=sys.stderr)
            return 2
        data = run_osv(osv_bin, bom)
        for result in data.get("results") or []:
            for pkg in result.get("packages") or []:
                pname = (pkg.get("package") or {}).get("name", "?")
                pver = (pkg.get("package") or {}).get("version", "?")
                for vuln in pkg.get("vulnerabilities") or []:
                    total += 1
                    level, score = severity_of(vuln)
                    vid = vuln.get("id", "?")
                    if level in ("HIGH", "CRITICAL"):
                        blocking.append(f"{bom}: {pname}@{pver} {vid} {level}"
                                        + (f" CVSS={score}" if score is not None else ""))
                    else:
                        print(f"[osv-gate] 非阻断 {level} {pname}@{pver} {vid}")
    if blocking:
        print("[osv-gate] 发现 HIGH/CRITICAL 漏洞：", file=sys.stderr)
        for line in blocking:
            print("  " + line, file=sys.stderr)
        return 1
    print(f"[osv-gate] OK：扫描 {len(boms)} 份 SBOM，{total} 条漏洞，无 HIGH/CRITICAL")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
