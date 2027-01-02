#!/usr/bin/env python3
"""P0-7 Secret 扫描覆盖演练（soak 完成后执行）。

1. 在临时目录生成含合成假密钥的 Java 源码，分别用 gitleaks（若可用）与
   Trivy secret 扫描，验证扫描器确实覆盖 Java 源码；随后删除临时文件。
2. 用 gitleaks 扫描工作树与 git 历史（排除未入库 .env 与构建产物）；若
   gitleaks 不可用（无二进制且镜像拉取失败），回退到 Trivy fs secret 扫描
   并明确记录阻塞原因，不伪造 gitleaks 结果。
3. 输出脱敏报告（仅规则 id / 文件相对路径 / 行号 / 计数，不含任何密钥值）。

用法：
  python scripts/drills/secret_scan_drill.py \
    --out D:/agent-base-evidence/gap-closure/gitleaks-report.json
"""

from __future__ import annotations

import argparse
import json
import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
import time
from datetime import datetime, timezone

REPO_ROOT = pathlib.Path(__file__).resolve().parents[2]
GITLEAKS_IMAGE = "zricethezav/gitleaks:latest"
TRIVY_IMAGE = "aquasec/trivy:0.77.0"
_SYNTHETIC_GH_PAT = "ghp_" + "A1b2C3d4E5f6G7h8I9j0K1l2M3n4O5p6Q7r8"
SYNTHETIC_JAVA = f"""public class SyntheticSecretDrill {{
    // 合成假密钥（仅用于验证扫描器覆盖 Java 源码；非真实凭据）
    static final String AWS_KEY = "AKIAIOSFODNN7EXAMPLE";
    static final String GH_PAT = "{_SYNTHETIC_GH_PAT}";
}}
"""


def now_iso() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def run(cmd: list[str], timeout: int = 300) -> tuple[int, str, str]:
    proc = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8",
                          errors="replace", timeout=timeout)
    return proc.returncode, proc.stdout, proc.stderr


def docker_image_present(image: str) -> bool:
    rc, _, _ = run(["docker", "image", "inspect", image], timeout=30)
    return rc == 0


def ensure_image(image: str, allow_pull: bool) -> tuple[bool, str]:
    if docker_image_present(image):
        return True, "present"
    if not allow_pull:
        return False, "image_missing_pull_disabled"
    rc, out, err = run(["docker", "pull", image], timeout=300)
    if rc == 0:
        return True, "pulled"
    return False, f"pull_failed: {(err or out).strip()[-200:]}"


def sanitize_gitleaks(report_path: pathlib.Path, repo_root: pathlib.Path) -> list[dict]:
    if not report_path.is_file():
        return []
    try:
        rows = json.loads(report_path.read_text(encoding="utf-8"))
    except Exception:
        return []
    findings = []
    for row in rows if isinstance(rows, list) else []:
        file_value = str(row.get("File") or "")
        try:
            rel = pathlib.Path(file_value).resolve().relative_to(repo_root.resolve()).as_posix()
        except Exception:
            rel = file_value.replace("\\", "/")
        findings.append({
            "rule": row.get("RuleID"),
            "file": rel,
            "start_line": row.get("StartLine"),
            "end_line": row.get("EndLine"),
            "description": row.get("Description"),
            "tags": row.get("Tags") or [],
        })
    return findings


def gitleaks_scan(mode: str, target: pathlib.Path, config: pathlib.Path | None,
                  out_dir: pathlib.Path, use_docker: bool) -> tuple[int, str]:
    report = out_dir / "gitleaks-report.json"
    if report.exists():
        report.unlink()
    if use_docker:
        args = [
            "docker", "run", "--rm", "--entrypoint", "gitleaks",
            "-v", f"{target.resolve().as_posix()}:/repo:ro",
            "-v", f"{out_dir.resolve().as_posix()}:/out",
            GITLEAKS_IMAGE,
            mode, "/repo", "--redact", "--report-format", "json",
            "--report-path", "/out/gitleaks-report.json", "--exit-code", "0",
        ]
        if config is not None:
            args += ["--config", "/repo/.gitleaks.toml"]
    else:
        args = ["gitleaks", mode, str(target), "--redact", "--report-format", "json",
                "--report-path", str(report), "--exit-code", "0"]
        if config is not None:
            args += ["--config", str(config)]
    rc, out, err = run(args, timeout=300)
    if mode == "git" and rc != 0:
        combined = (err or out)
        if "unknown command" in combined or "Incorrect Usage" in combined or "not found" in combined:
            if use_docker:
                retry = [
                    "docker", "run", "--rm", "--entrypoint", "gitleaks",
                    "-v", f"{target.resolve().as_posix()}:/repo:ro",
                    "-v", f"{out_dir.resolve().as_posix()}:/out",
                    GITLEAKS_IMAGE,
                    "detect", "--source", "/repo", "--redact", "--report-format", "json",
                    "--report-path", "/out/gitleaks-report.json", "--exit-code", "0",
                ]
                if config is not None:
                    retry += ["--config", "/repo/.gitleaks.toml"]
            else:
                retry = ["gitleaks", "detect", "--source", str(target), "--redact",
                         "--report-format", "json", "--report-path", str(report), "--exit-code", "0"]
                if config is not None:
                    retry += ["--config", str(config)]
            rc, out, err = run(retry, timeout=300)
    return rc, (err or out)[-500:]


def trivy_secret_scan(target: pathlib.Path, out_dir: pathlib.Path,
                      extra_skip: list[str] | None = None) -> tuple[int, list[dict], str]:
    report = out_dir / "trivy-secret.json"
    if report.exists():
        report.unlink()
    args = [
        "docker", "run", "--rm",
        "-v", f"{target.resolve().as_posix()}:/scan:ro",
        "-v", f"{out_dir.resolve().as_posix()}:/out",
        TRIVY_IMAGE, "fs", "--scanners", "secret", "--offline-scan",
        "--exit-code", "0", "--format", "json", "--output", "/out/trivy-secret.json",
    ]
    for skip in extra_skip or []:
        args += ["--skip-dirs", skip]
    args.append("/scan")
    rc, out, err = run(args, timeout=300)
    findings: list[dict] = []
    if report.is_file():
        try:
            doc = json.loads(report.read_text(encoding="utf-8"))
            for result in doc.get("Results") or []:
                target_name = result.get("Target") or ""
                for secret in result.get("Secrets") or []:
                    findings.append({
                        "rule": secret.get("RuleID"),
                        "file": target_name.replace("\\", "/"),
                        "start_line": secret.get("StartLine"),
                        "end_line": secret.get("EndLine"),
                        "category": secret.get("Category"),
                    })
        except Exception as exc:
            return rc, findings, f"parse_error: {exc}"
    return rc, findings, (err or out)[-300:]


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--out", default="D:/agent-base-evidence/gap-closure/gitleaks-report.json")
    ap.add_argument("--repo", default=str(REPO_ROOT))
    ap.add_argument("--no-pull", action="store_true", help="不自动 docker pull gitleaks 镜像")
    ap.add_argument("--skip-history", action="store_true")
    args = ap.parse_args()

    repo = pathlib.Path(args.repo).resolve()
    out_path = pathlib.Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    work_root = pathlib.Path("D:/capy-work") if pathlib.Path("D:/capy-work").exists() else pathlib.Path(tempfile.gettempdir())
    work_root.mkdir(parents=True, exist_ok=True)
    started = time.time()

    result: dict = {
        "drill": "secret-scan-coverage",
        "started_at": now_iso(),
        "repo": str(repo),
        "synthetic_java_coverage": {},
        "worktree_scan": {},
        "git_history_scan": {},
        "scanner": None,
        "status": "failed",
    }

    gitleaks_native = shutil.which("gitleaks") is not None
    gitleaks_docker_ready = False
    gitleaks_note = ""
    if not gitleaks_native and shutil.which("docker"):
        gitleaks_docker_ready, gitleaks_note = ensure_image(GITLEAKS_IMAGE, not args.no_pull)
    trivy_ready = shutil.which("docker") is not None and docker_image_present(TRIVY_IMAGE)

    temp_dir = pathlib.Path(tempfile.mkdtemp(prefix="secret-drill-", dir=str(work_root)))
    try:
        (temp_dir / "SyntheticSecretDrill.java").write_text(SYNTHETIC_JAVA, encoding="utf-8")
        out_dir = temp_dir / "out"
        out_dir.mkdir()

        # 1) 合成 Java 源码覆盖验证：gitleaks（若可用）
        synthetic: dict = {"file": "SyntheticSecretDrill.java", "gitleaks_detected": False,
                           "trivy_detected": False}
        if gitleaks_native or gitleaks_docker_ready:
            rc, err = gitleaks_scan("dir", temp_dir, None, out_dir, not gitleaks_native)
            findings = sanitize_gitleaks(out_dir / "gitleaks-report.json", temp_dir)
            synthetic["gitleaks_rc"] = rc
            synthetic["gitleaks_rules"] = sorted({f["rule"] for f in findings if f.get("rule")})
            synthetic["gitleaks_findings"] = len(findings)
            synthetic["gitleaks_detected"] = len(findings) > 0
            if not findings and err:
                synthetic["gitleaks_error"] = err
        else:
            synthetic["gitleaks_error"] = gitleaks_note or "gitleaks_unavailable"

        # 2) 合成 Java 源码覆盖验证：Trivy secret
        if trivy_ready:
            rc, findings, err = trivy_secret_scan(temp_dir, out_dir)
            synthetic["trivy_rc"] = rc
            synthetic["trivy_rules"] = sorted({f["rule"] for f in findings if f.get("rule")})
            synthetic["trivy_findings"] = len(findings)
            synthetic["trivy_detected"] = len(findings) > 0
            if not findings and err:
                synthetic["trivy_error"] = err
        else:
            synthetic["trivy_error"] = "trivy_image_unavailable"
        result["synthetic_java_coverage"] = synthetic

        # 3) 仓库工作树 + git 历史扫描
        config = repo / ".gitleaks.toml"
        if gitleaks_native or gitleaks_docker_ready:
            result["scanner"] = "gitleaks"
            result["gitleaks_mode"] = "native" if gitleaks_native else "docker"
            repo_out = pathlib.Path(tempfile.mkdtemp(prefix="secret-repo-out-", dir=str(work_root)))
            try:
                rc, err = gitleaks_scan("dir", repo, config if config.is_file() else None,
                                        repo_out, not gitleaks_native)
                wt = sanitize_gitleaks(repo_out / "gitleaks-report.json", repo)
                result["worktree_scan"] = {"rc": rc, "findings_count": len(wt), "findings": wt,
                                           "redacted": True}
                if not args.skip_history:
                    hist_out = pathlib.Path(tempfile.mkdtemp(prefix="secret-hist-out-", dir=str(work_root)))
                    try:
                        rc2, err2 = gitleaks_scan("git", repo, config if config.is_file() else None,
                                                  hist_out, not gitleaks_native)
                        hist = sanitize_gitleaks(hist_out / "gitleaks-report.json", repo)
                        result["git_history_scan"] = {"rc": rc2, "findings_count": len(hist),
                                                      "findings": hist, "redacted": True}
                    finally:
                        shutil.rmtree(hist_out, ignore_errors=True)
                else:
                    result["git_history_scan"] = {"skipped": True, "reason": "skip_history_flag"}
            finally:
                shutil.rmtree(repo_out, ignore_errors=True)
        elif trivy_ready:
            result["scanner"] = "trivy-secret-fallback"
            result["gitleaks_blocked"] = gitleaks_note or "gitleaks_unavailable"
            repo_out = pathlib.Path(tempfile.mkdtemp(prefix="secret-repo-out-", dir=str(work_root)))
            try:
                rc, findings, err = trivy_secret_scan(
                    repo, repo_out,
                    extra_skip=[".git", "target", "node_modules", "backups", ".next", "playwright-report"])
                # Trivy 不读 .gitleaks.toml：额外过滤未入库 .env 与构建目录
                filtered = [f for f in findings
                            if not f["file"].endswith("/.env") and f["file"] != ".env"
                            and "/target/" not in f["file"] and not f["file"].startswith("target/")]
                result["worktree_scan"] = {"rc": rc, "findings_count": len(filtered),
                                           "findings": filtered, "redacted": True}
                result["git_history_scan"] = {"skipped": True,
                                              "reason": "trivy_secret_fallback_no_git_history"}
            finally:
                shutil.rmtree(repo_out, ignore_errors=True)
        else:
            result["scanner"] = "none"
            result["blocked_reason"] = "gitleaks 与 trivy 均不可用（无二进制/镜像拉取失败）"

        synthetic_ok = synthetic.get("gitleaks_detected") or synthetic.get("trivy_detected")
        result["synthetic_java_coverage_ok"] = bool(synthetic_ok)
        result["elapsed_seconds"] = round(time.time() - started, 1)
        result["finished_at"] = now_iso()
        result["status"] = "passed" if (synthetic_ok and result["scanner"] in ("gitleaks", "trivy-secret-fallback")) else "failed"
        out_path.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(json.dumps({
            "status": result["status"],
            "scanner": result["scanner"],
            "synthetic_java_coverage_ok": result["synthetic_java_coverage_ok"],
            "worktree_findings": result.get("worktree_scan", {}).get("findings_count"),
            "history_findings": result.get("git_history_scan", {}).get("findings_count"),
            "out": str(out_path),
        }, ensure_ascii=False, indent=2))
        return 0 if result["status"] == "passed" else 1
    finally:
        shutil.rmtree(temp_dir, ignore_errors=True)


if __name__ == "__main__":
    raise SystemExit(main())
