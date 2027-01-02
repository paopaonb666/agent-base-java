#!/usr/bin/env python3
"""P0-7 Java 依赖漏洞扫描（OSV API，无需 NVD key / osv-scanner 二进制）。

解析 Maven 依赖清单（`mvn dependency:list` 输出）→ OSV querybatch → 详情严重度
→ 脱敏 JSON 报告（包坐标/版本/漏洞 id/严重度/CVSS/摘要，不含任何凭据）。

用法：
  python scripts/drills/dependency_vuln_scan.py \
    --deps-file D:/agent-base-evidence/maven-deps.txt \
    --out D:/agent-base-evidence/gap-closure/dependency-vuln-report.json
"""

from __future__ import annotations

import argparse
import json
import pathlib
import re
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone

PATTERN = re.compile(r"^\s+([^:]+):([^:]+):([^:]+):([^:]+):([^\s]+)")


def now_iso() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def post_json(url: str, payload: dict, timeout: int = 60) -> dict:
    req = urllib.request.Request(url, data=json.dumps(payload).encode("utf-8"),
                                 headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


def get_json(url: str, timeout: int = 30) -> dict:
    req = urllib.request.Request(url, headers={"Accept": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


def parse_deps(path: pathlib.Path) -> list[tuple[str, str, str]]:
    deps: set[tuple[str, str, str]] = set()
    for line in path.read_text(encoding="utf-8", errors="replace").splitlines():
        m = PATTERN.match(line)
        if not m:
            continue
        g, a, typ, ver, _scope = m.groups()
        if g.startswith("io.github.paopaonb666"):
            continue
        if typ not in ("jar", "bundle"):
            continue
        deps.add((g, a, ver))
    return sorted(deps)


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--deps-file", default="D:/agent-base-evidence/maven-deps.txt")
    ap.add_argument("--out", default="D:/agent-base-evidence/gap-closure/dependency-vuln-report.json")
    ap.add_argument("--batch-size", type=int, default=200)
    args = ap.parse_args()

    deps_path = pathlib.Path(args.deps_file)
    out_path = pathlib.Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    started = time.time()
    result: dict = {
        "drill": "dependency-vulnerability-scan",
        "scanner": "osv-api",
        "started_at": now_iso(),
        "deps_source": str(deps_path),
        "status": "failed",
    }
    if not deps_path.is_file():
        result["error"] = f"依赖清单不存在: {deps_path}"
        out_path.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(json.dumps(result, ensure_ascii=False, indent=2))
        return 2

    deps = parse_deps(deps_path)
    result["dependency_count"] = len(deps)
    findings: list[dict] = []
    vuln_cache: dict[str, dict] = {}
    errors: list[str] = []
    try:
        for start in range(0, len(deps), args.batch_size):
            chunk = deps[start:start + args.batch_size]
            queries = [{"package": {"ecosystem": "Maven", "name": f"{g}:{a}"}, "version": v}
                       for g, a, v in chunk]
            batch = post_json("https://api.osv.dev/v1/querybatch", {"queries": queries})
            for (g, a, v), item in zip(chunk, batch.get("results") or []):
                for vuln in item.get("vulns") or []:
                    vid = vuln.get("id")
                    if not vid:
                        continue
                    findings.append({"package": f"{g}:{a}", "version": v, "id": vid})
                    vuln_cache.setdefault(vid, {})
        result["raw_findings"] = len(findings)
        for vid in list(vuln_cache):
            try:
                vuln_cache[vid] = get_json(f"https://api.osv.dev/v1/vulns/{vid}")
            except Exception as exc:
                vuln_cache[vid] = {"id": vid, "error": str(exc)}
                errors.append(f"{vid}: {exc}")
        summary = []
        for item in findings:
            detail = vuln_cache.get(item["id"], {})
            severity = str((detail.get("database_specific") or {}).get("severity") or "")
            cvss = [s.get("score") for s in (detail.get("severity") or []) if s.get("score")]
            summary.append({
                **item,
                "summary": str(detail.get("summary") or "")[:200],
                "severity": severity,
                "cvss": cvss,
            })
        high_critical = [f for f in summary if f["severity"].upper() in ("HIGH", "CRITICAL")]
        result["vulnerability_count"] = len(summary)
        result["high_critical_count"] = len(high_critical)
        result["findings"] = summary
        if errors:
            result["detail_errors"] = errors[:20]
        result["status"] = "passed"
    except urllib.error.HTTPError as exc:
        result["error"] = f"OSV HTTP {exc.code}"
    except Exception as exc:
        result["error"] = f"{type(exc).__name__}: {exc}"
    result["elapsed_seconds"] = round(time.time() - started, 1)
    result["finished_at"] = now_iso()
    out_path.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({
        "status": result["status"],
        "dependency_count": result.get("dependency_count"),
        "vulnerability_count": result.get("vulnerability_count"),
        "high_critical_count": result.get("high_critical_count"),
        "error": result.get("error"),
        "out": str(out_path),
    }, ensure_ascii=False, indent=2))
    return 0 if result["status"] == "passed" else 1


if __name__ == "__main__":
    raise SystemExit(main())
