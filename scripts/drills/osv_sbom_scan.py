#!/usr/bin/env python3
"""P0-7 CycloneDX SBOM → OSV API 漏洞扫描（无需 osv-scanner 二进制）。

解析 Trivy/CycloneDX 生成的 SBOM JSON 中的 components[].purl，按 OSV
querybatch 查询并输出脱敏报告（purl/漏洞 id/严重度/CVSS/摘要）。

用法：
  python scripts/drills/osv_sbom_scan.py \
    --sbom D:/agent-base-evidence/security/sbom-final.json \
    --out D:/agent-base-evidence/gap-closure/sbom-osv-final.json
"""

from __future__ import annotations

import argparse
import json
import pathlib
import time
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timezone


def now_iso() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def post_json(url: str, payload: dict, timeout: int = 90) -> dict:
    req = urllib.request.Request(url, data=json.dumps(payload).encode("utf-8"),
                                 headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


def get_json(url: str, timeout: int = 30) -> dict:
    req = urllib.request.Request(url, headers={"Accept": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


def purl_to_query(purl: str) -> dict | None:
    raw = purl.split("#", 1)[0].split("?", 1)[0]
    if not raw.startswith("pkg:"):
        return None
    body = raw[4:]
    if "/" not in body or "@" not in body:
        return None
    ptype, rest = body.split("/", 1)
    name_part, version = rest.rsplit("@", 1)
    name_part = urllib.parse.unquote(name_part)
    version = urllib.parse.unquote(version)
    if not name_part or not version:
        return None
    if ptype == "maven":
        parts = name_part.split("/")
        if len(parts) < 2:
            return None
        name = f"{parts[0]}:{parts[1]}"
        return {"package": {"ecosystem": "Maven", "name": name}, "version": version}
    if ptype == "npm":
        return {"package": {"ecosystem": "npm", "name": name_part}, "version": version}
    if ptype == "pypi":
        return {"package": {"ecosystem": "PyPI", "name": name_part}, "version": version}
    if ptype == "golang":
        return {"package": {"ecosystem": "Go", "name": name_part}, "version": version}
    return None


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--sbom", required=True)
    ap.add_argument("--out", default="D:/agent-base-evidence/gap-closure/sbom-osv-final.json")
    ap.add_argument("--batch-size", type=int, default=200)
    args = ap.parse_args()

    sbom_path = pathlib.Path(args.sbom)
    out_path = pathlib.Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    started = time.time()
    result: dict = {
        "drill": "sbom-osv-scan",
        "scanner": "osv-api",
        "started_at": now_iso(),
        "sbom": str(sbom_path),
        "status": "failed",
    }
    if not sbom_path.is_file():
        result["error"] = f"SBOM 不存在: {sbom_path}"
        out_path.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(json.dumps(result, ensure_ascii=False, indent=2))
        return 2

    doc = json.loads(sbom_path.read_text(encoding="utf-8", errors="replace"))
    components = doc.get("components") or []
    purls: list[str] = []
    for comp in components:
        purl = comp.get("purl")
        if isinstance(purl, str) and purl:
            purls.append(purl)
    purls = sorted(set(purls))
    queries: list[dict] = []
    query_purls: list[str] = []
    skipped = 0
    for purl in purls:
        q = purl_to_query(purl)
        if q is None:
            skipped += 1
            continue
        queries.append(q)
        query_purls.append(purl)
    result["component_count"] = len(components)
    result["purl_count"] = len(purls)
    result["queried_count"] = len(queries)
    result["skipped_unsupported_purls"] = skipped

    findings: list[dict] = []
    vuln_cache: dict[str, dict] = {}
    try:
        for start in range(0, len(queries), args.batch_size):
            chunk_q = queries[start:start + args.batch_size]
            chunk_p = query_purls[start:start + args.batch_size]
            batch = post_json("https://api.osv.dev/v1/querybatch", {"queries": chunk_q})
            for purl, item in zip(chunk_p, batch.get("results") or []):
                for vuln in item.get("vulns") or []:
                    vid = vuln.get("id")
                    if not vid:
                        continue
                    findings.append({"purl": purl, "id": vid})
                    vuln_cache.setdefault(vid, {})
        for vid in list(vuln_cache):
            try:
                vuln_cache[vid] = get_json(f"https://api.osv.dev/v1/vulns/{vid}")
            except Exception as exc:
                vuln_cache[vid] = {"id": vid, "error": str(exc)}
        summary = []
        for item in findings:
            detail = vuln_cache.get(item["id"], {})
            summary.append({
                **item,
                "summary": str(detail.get("summary") or "")[:200],
                "severity": str((detail.get("database_specific") or {}).get("severity") or ""),
                "cvss": [s.get("score") for s in (detail.get("severity") or []) if s.get("score")],
            })
        high_critical = [f for f in summary if f["severity"].upper() in ("HIGH", "CRITICAL")]
        result["vulnerability_count"] = len(summary)
        result["high_critical_count"] = len(high_critical)
        result["findings"] = summary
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
        "component_count": result.get("component_count"),
        "queried_count": result.get("queried_count"),
        "vulnerability_count": result.get("vulnerability_count"),
        "high_critical_count": result.get("high_critical_count"),
        "error": result.get("error"),
        "out": str(out_path),
    }, ensure_ascii=False, indent=2))
    return 0 if result["status"] == "passed" else 1


if __name__ == "__main__":
    raise SystemExit(main())
