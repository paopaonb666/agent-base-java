#!/usr/bin/env python3
"""P0-7 最终镜像重建 + Trivy 全量扫描（OS + Java library）+ CycloneDX SBOM + OSV 扫描。

仅在 soak 完成后执行。为避免 Docker socket 挂载差异，先 `docker save` 镜像为
tar 再让 Trivy 容器用 `--input` 扫描；Trivy 数据库缓存放在 D:/capy-work/trivy-cache。

证据：
  - D:/agent-base-evidence/security/trivy-image-full-final.json
  - D:/agent-base-evidence/security/sbom-final.json
  - D:/agent-base-evidence/gap-closure/sbom-osv-final.json
  - D:/agent-base-evidence/gap-closure/final-image-scan-summary.json
"""

from __future__ import annotations

import argparse
import json
import pathlib
import shutil
import subprocess
import sys
import time
from datetime import datetime, timezone

REPO_ROOT = pathlib.Path(__file__).resolve().parents[2]
TRIVY_IMAGE = "aquasec/trivy:0.77.0"


def now_iso() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def run(cmd: list[str], timeout: int, log_file: pathlib.Path | None = None) -> tuple[int, str]:
    try:
        if log_file is None:
            proc = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8",
                                  errors="replace", timeout=timeout)
            return proc.returncode, (proc.stderr or proc.stdout)[-2000:]
        with log_file.open("w", encoding="utf-8", errors="replace") as handle:
            proc = subprocess.run(cmd, stdout=handle, stderr=subprocess.STDOUT, timeout=timeout)
        return proc.returncode, ""
    except subprocess.TimeoutExpired:
        return 124, f"timeout after {timeout}s"


def trivy_scan(args: list[str], cache_dir: pathlib.Path, out_dir: pathlib.Path,
               work_dir: pathlib.Path, timeout: int = 600) -> tuple[int, str]:
    cmd = [
        "docker", "run", "--rm",
        "-v", f"{work_dir.resolve().as_posix()}:/work:ro",
        "-v", f"{out_dir.resolve().as_posix()}:/out",
        "-v", f"{cache_dir.resolve().as_posix()}:/root/.cache/trivy",
        TRIVY_IMAGE,
    ] + args
    return run(cmd, timeout)


def summarize_trivy(report: pathlib.Path) -> dict:
    if not report.is_file():
        return {"error": "report_missing"}
    try:
        doc = json.loads(report.read_text(encoding="utf-8", errors="replace"))
    except Exception as exc:
        return {"error": f"parse_error: {exc}"}
    counts = {"CRITICAL": 0, "HIGH": 0, "MEDIUM": 0, "LOW": 0, "UNKNOWN": 0}
    by_type: dict[str, int] = {}
    high_critical: list[dict] = []
    for result in doc.get("Results") or []:
        target_type = result.get("Type") or "unknown"
        for vuln in result.get("Vulnerabilities") or []:
            severity = str(vuln.get("Severity") or "UNKNOWN").upper()
            counts[severity] = counts.get(severity, 0) + 1
            by_type[target_type] = by_type.get(target_type, 0) + 1
            if severity in ("HIGH", "CRITICAL"):
                high_critical.append({
                    "id": vuln.get("VulnerabilityID"),
                    "package": vuln.get("PkgName"),
                    "installed_version": vuln.get("InstalledVersion"),
                    "fixed_version": vuln.get("FixedVersion"),
                    "severity": severity,
                    "target_type": target_type,
                })
    return {"severity_counts": counts, "by_target_type": by_type,
            "high_critical": high_critical[:200], "high_critical_count": len(high_critical)}


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--repo", default=str(REPO_ROOT))
    ap.add_argument("--image", default="agent-base-java:final")
    ap.add_argument("--trivy-out", default="D:/agent-base-evidence/security/trivy-image-full-final.json")
    ap.add_argument("--sbom-out", default="D:/agent-base-evidence/security/sbom-final.json")
    ap.add_argument("--osv-out", default="D:/agent-base-evidence/gap-closure/sbom-osv-final.json")
    ap.add_argument("--summary-out", default="D:/agent-base-evidence/gap-closure/final-image-scan-summary.json")
    ap.add_argument("--build-log", default="D:/agent-base-evidence/gap-closure/final-image-build.log")
    ap.add_argument("--skip-build", action="store_true")
    args = ap.parse_args()

    repo = pathlib.Path(args.repo).resolve()
    trivy_out = pathlib.Path(args.trivy_out)
    sbom_out = pathlib.Path(args.sbom_out)
    osv_out = pathlib.Path(args.osv_out)
    summary_out = pathlib.Path(args.summary_out)
    build_log = pathlib.Path(args.build_log)
    for p in (trivy_out, sbom_out, osv_out, summary_out, build_log):
        p.parent.mkdir(parents=True, exist_ok=True)
    work_root = pathlib.Path("D:/capy-work") if pathlib.Path("D:/capy-work").exists() else pathlib.Path(".")
    work_root.mkdir(parents=True, exist_ok=True)
    cache_dir = work_root / "trivy-cache"
    cache_dir.mkdir(exist_ok=True)
    out_dir = work_root / "final-image-out"
    if out_dir.exists():
        shutil.rmtree(out_dir, ignore_errors=True)
    out_dir.mkdir(parents=True)

    started = time.time()
    summary: dict = {
        "drill": "final-image-full-scan",
        "started_at": now_iso(),
        "image": args.image,
        "status": "failed",
        "trivy_image": TRIVY_IMAGE,
    }

    if not args.skip_build:
        build_started = time.time()
        rc, _ = run(["docker", "build", "-t", args.image, "."], timeout=1800, log_file=build_log)
        summary["build_rc"] = rc
        summary["build_seconds"] = round(time.time() - build_started, 1)
        summary["build_log"] = str(build_log)
        if rc != 0:
            summary["error"] = "docker build failed"
            summary_out.write_text(json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
            print(json.dumps(summary, ensure_ascii=False, indent=2))
            return 1

    image_tar = work_root / "final-image.tar"
    if image_tar.exists():
        image_tar.unlink()
    save_started = time.time()
    rc, err = run(["docker", "save", "-o", str(image_tar), args.image], timeout=900)
    summary["docker_save_rc"] = rc
    summary["docker_save_seconds"] = round(time.time() - save_started, 1)
    if rc != 0 or not image_tar.is_file():
        summary["error"] = f"docker save failed: {err}"
        summary_out.write_text(json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(json.dumps(summary, ensure_ascii=False, indent=2))
        return 1
    work_tar = out_dir / "image.tar"
    shutil.move(str(image_tar), str(work_tar))
    try:
        # 1) 全量漏洞扫描：OS + Java library（需要 Java DB）
        full_report = out_dir / "trivy-full.json"
        scan_started = time.time()
        rc, err = trivy_scan(
            ["image", "--input", "/work/image.tar", "--scanners", "vuln",
             "--pkg-types", "os,library", "--timeout", "15m",
             "--format", "json", "--output", "/out/trivy-full.json", "--exit-code", "0"],
            cache_dir, out_dir, out_dir, timeout=1800)
        summary["full_scan_rc"] = rc
        summary["full_scan_seconds"] = round(time.time() - scan_started, 1)
        full_ok = rc == 0 and full_report.is_file()
        if full_ok:
            shutil.copyfile(full_report, trivy_out)
            summary["scan_scope"] = "os+library"
            summary["trivy_image_full"] = str(trivy_out)
            summary["vuln_summary"] = summarize_trivy(trivy_out)
        else:
            summary["full_scan_error"] = err
            if full_report.exists():
                full_report.unlink()
            # 2) 回退：OS-only 扫描（Java DB 下载失败时至少留 OS 证据）；
            # 单独文件保存并标记 partial，绝不冒充全量结果。
            os_report = out_dir / "trivy-os.json"
            rc_os, err_os = trivy_scan(
                ["image", "--input", "/work/image.tar", "--scanners", "vuln",
                 "--pkg-types", "os", "--skip-java-db-update", "--timeout", "15m",
                 "--format", "json", "--output", "/out/trivy-os.json", "--exit-code", "0"],
                cache_dir, out_dir, out_dir, timeout=900)
            summary["os_only_fallback_rc"] = rc_os
            if rc_os != 0:
                summary["os_only_fallback_error"] = err_os
            if rc_os == 0 and os_report.is_file():
                os_fallback_out = trivy_out.parent / "trivy-image-os-fallback-final.json"
                shutil.copyfile(os_report, os_fallback_out)
                summary["scan_scope"] = "os_only_fallback"
                summary["trivy_image_os_fallback"] = str(os_fallback_out)
                summary["vuln_summary_os_only"] = summarize_trivy(os_fallback_out)
                summary["warning"] = "全量 os,library 扫描失败，仅产出 OS-only 回退证据；不得宣称全量通过"

        # 3) CycloneDX SBOM
        sbom_report = out_dir / "sbom.json"
        rc_sbom, err_sbom = trivy_scan(
            ["image", "--input", "/work/image.tar", "--format", "cyclonedx",
             "--output", "/out/sbom.json", "--timeout", "15m"],
            cache_dir, out_dir, out_dir, timeout=900)
        summary["sbom_rc"] = rc_sbom
        if rc_sbom == 0 and sbom_report.is_file():
            shutil.copyfile(sbom_report, sbom_out)
            summary["sbom"] = str(sbom_out)
            # 4) OSV 扫描 SBOM
            script = repo / "scripts" / "drills" / "osv_sbom_scan.py"
            osv_started = time.time()
            rc_osv, err_osv = run(
                [sys.executable, str(script), "--sbom", str(sbom_out), "--out", str(osv_out)],
                timeout=900)
            summary["osv_rc"] = rc_osv
            summary["osv_seconds"] = round(time.time() - osv_started, 1)
            if osv_out.is_file():
                try:
                    osv_doc = json.loads(osv_out.read_text(encoding="utf-8"))
                    summary["osv_summary"] = {
                        "component_count": osv_doc.get("component_count"),
                        "queried_count": osv_doc.get("queried_count"),
                        "vulnerability_count": osv_doc.get("vulnerability_count"),
                        "high_critical_count": osv_doc.get("high_critical_count"),
                        "status": osv_doc.get("status"),
                    }
                except Exception as exc:
                    summary["osv_parse_error"] = str(exc)
            else:
                summary["osv_error"] = err_osv
        else:
            summary["sbom_error"] = err_sbom

        ok = summary.get("scan_scope") == "os+library" and summary.get("sbom_rc") == 0
        summary["status"] = "passed" if ok else ("partial" if summary.get("scan_scope") == "os_only_fallback" else "failed")
        summary["elapsed_seconds"] = round(time.time() - started, 1)
        summary["finished_at"] = now_iso()
        summary_out.write_text(json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(json.dumps({
            "status": summary["status"],
            "build_seconds": summary.get("build_seconds"),
            "full_scan_rc": summary.get("full_scan_rc"),
            "os_only_fallback_rc": summary.get("os_only_fallback_rc"),
            "vuln_summary": summary.get("vuln_summary"),
            "sbom_rc": summary.get("sbom_rc"),
            "osv_summary": summary.get("osv_summary"),
            "summary": str(summary_out),
        }, ensure_ascii=False, indent=2))
        return 0 if ok else 1
    finally:
        shutil.rmtree(out_dir, ignore_errors=True)


if __name__ == "__main__":
    raise SystemExit(main())
