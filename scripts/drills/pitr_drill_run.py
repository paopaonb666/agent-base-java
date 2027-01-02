#!/usr/bin/env python3
"""P0-8 PITR 真实演练编排：启动一次性 MySQL 8 容器（开启 binlog），
运行 scripts/pitr_drill.sh 完成基线备份 → 增量 → 模拟误操作 → 恢复 +
binlog 重放到误操作前，并输出脱敏证据。

使用 mysql:8.0 作为服务端（与 HA compose 一致），mysql:8.0-debian 作为
mysqlbinlog 客户端回退镜像，验证官方 minimal 镜像缺少 mysqlbinlog 时的
docker cp + 临时挂载重放路径。不触碰生产库 / HA 容器。
"""

from __future__ import annotations

import argparse
import json
import os
import pathlib
import secrets
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.parse
from datetime import datetime, timezone

REPO_ROOT = pathlib.Path(__file__).resolve().parents[2]
SCRIPT_DIR = pathlib.Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))
import _drill_common as common  # noqa: E402

CONTAINER = "agent-base-pitr-drill-mysql"
SOURCE_DB = "agent_base_drill_pitr"


def now_iso() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def run(cmd: list[str], env: dict[str, str] | None = None, timeout: int = 120) -> tuple[int, str]:
    proc = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8",
                          errors="replace", timeout=timeout, env=env)
    return proc.returncode, (proc.stdout + proc.stderr).strip()


def main() -> int:
    common.configure_console()
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--server-image", default="mysql:8.0")
    ap.add_argument("--binlog-image", default="mysql:8.0-debian")
    ap.add_argument("--port", type=int, default=13308)
    ap.add_argument("--evidence", default="D:/agent-base-evidence/gap-closure/pitr-drill.json")
    ap.add_argument("--report", default="D:/agent-base-evidence/gap-closure/pitr-drill-report.json")
    ap.add_argument("--keep-container", action="store_true")
    args = ap.parse_args()

    evidence_path = pathlib.Path(args.evidence)
    report_path = pathlib.Path(args.report)
    evidence_path.parent.mkdir(parents=True, exist_ok=True)
    report_path.parent.mkdir(parents=True, exist_ok=True)
    bash_bin = common.find_git_bash()
    password = secrets.token_urlsafe(24)
    work_root = pathlib.Path("D:/capy-work") if pathlib.Path("D:/capy-work").exists() else pathlib.Path(tempfile.gettempdir())
    backup_dir = pathlib.Path(tempfile.mkdtemp(prefix="pitr-drill-backup-", dir=str(work_root)))
    evidence: dict = {
        "drill": "pitr-replay",
        "started_at": now_iso(),
        "server_image": args.server_image,
        "binlog_client_image": args.binlog_image,
        "source_database": SOURCE_DB,
        "status": "failed",
    }
    log_tail = ""

    def mysql_exec(sql: str) -> tuple[int, str]:
        env = os.environ.copy()
        env["MYSQL_PWD"] = password
        return run(["docker", "exec", "-i", "-e", f"MYSQL_PWD={password}", CONTAINER,
                    "mysql", "-h127.0.0.1", "-P3306", "-uroot", "-N", "-B", "-e", sql], env=env, timeout=60)

    try:
        run(["docker", "rm", "-f", CONTAINER], timeout=30)
        start = run([
            "docker", "run", "-d", "--rm", "--name", CONTAINER,
            "-p", f"127.0.0.1:{args.port}:3306",
            "-e", f"MYSQL_ROOT_PASSWORD={password}",
            "-e", f"MYSQL_DATABASE={SOURCE_DB}",
            args.server_image,
            "--log-bin=mysql-bin", "--binlog-format=ROW", "--binlog-row-image=FULL",
            "--server-id=1", "--character-set-server=utf8mb4",
            "--collation-server=utf8mb4_unicode_ci",
        ], timeout=120)
        if start[0] != 0:
            raise RuntimeError(f"启动一次性 MySQL 容器失败: {start[1][:300]}")

        deadline = time.time() + 120
        ready = False
        while time.time() < deadline:
            rc, _ = mysql_exec("SELECT 1")
            if rc == 0:
                ready = True
                break
            time.sleep(2)
        if not ready:
            raise RuntimeError("一次性 MySQL 容器未在 120s 内就绪")

        ddl = (
            f"DROP DATABASE IF EXISTS `{SOURCE_DB}`; CREATE DATABASE `{SOURCE_DB}` "
            "CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci; "
            f"USE `{SOURCE_DB}`; "
            "CREATE TABLE thread_index (id VARCHAR(64) PRIMARY KEY); "
            "CREATE TABLE runs (id VARCHAR(64) PRIMARY KEY); "
            "CREATE TABLE usage_records (id BIGINT PRIMARY KEY AUTO_INCREMENT); "
            "CREATE TABLE run_events (id BIGINT PRIMARY KEY AUTO_INCREMENT);"
        )
        rc_ddl, out_ddl = mysql_exec(ddl)
        if rc_ddl != 0:
            raise RuntimeError(f"初始化演练库失败: {out_ddl[:300]}")

        env = common.configure_java_env(os.environ.copy())
        env.update({
            "MYSQL_CLIENT_CONTAINER": CONTAINER,
            "MYSQL_BINLOG_CLIENT_IMAGE": args.binlog_image,
            "MYSQL_HOST": "127.0.0.1",
            "MYSQL_PORT": str(args.port),
            "MYSQL_USER": "root",
            "MYSQL_PASSWORD": password,
            "PITR_SOURCE_DB": SOURCE_DB,
            "PITR_BACKUP_DIR": backup_dir.as_posix(),
            "PITR_REPORT": report_path.as_posix(),
            "KEEP_PITR_BACKUP": "0",
        })
        pitr_script = (REPO_ROOT / "scripts" / "pitr_drill.sh").as_posix()
        started = time.time()
        proc = subprocess.run([bash_bin, pitr_script], cwd=str(REPO_ROOT), env=env,
                              capture_output=True, text=True, encoding="utf-8", errors="replace",
                              timeout=360)
        elapsed = round(time.time() - started, 1)
        log_tail = (proc.stdout + "\n" + proc.stderr).strip()[-3000:]
        evidence["elapsed_seconds"] = elapsed
        evidence["exit_code"] = proc.returncode
        if report_path.is_file():
            report = json.loads(report_path.read_text(encoding="utf-8"))
            safe = {k: v for k, v in report.items()
                    if not any(secret_word in k.lower() for secret_word in ("password", "secret", "key"))}
            evidence["report"] = safe
            evidence["status"] = "passed" if (
                proc.returncode == 0
                and report.get("probe_ok") is True
                and report.get("bad_changes_excluded") is True
            ) else "failed"
        else:
            evidence["status"] = "failed"
            evidence["error"] = "pitr_drill.sh 未生成报告"
        if proc.returncode != 0:
            evidence["log_tail"] = log_tail
        evidence["finished_at"] = now_iso()
        evidence_path.write_text(json.dumps(evidence, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(json.dumps({
            "status": evidence["status"],
            "exit_code": proc.returncode,
            "elapsed_seconds": elapsed,
            "report": evidence.get("report"),
            "error": evidence.get("error"),
            "log_tail": (evidence.get("log_tail") or "")[-1200:] if evidence["status"] != "passed" else None,
            "out": str(evidence_path),
        }, ensure_ascii=False, indent=2))
        return 0 if evidence["status"] == "passed" else 1
    except Exception as exc:
        evidence["error"] = f"{type(exc).__name__}: {exc}"
        evidence["finished_at"] = now_iso()
        if log_tail:
            evidence["log_tail"] = log_tail[-2000:]
        evidence_path.write_text(json.dumps(evidence, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(json.dumps({"status": "failed", "error": evidence["error"], "out": str(evidence_path)},
                         ensure_ascii=False, indent=2))
        return 1
    finally:
        if not args.keep_container:
            run(["docker", "rm", "-f", CONTAINER], timeout=60)
        shutil.rmtree(backup_dir, ignore_errors=True)


if __name__ == "__main__":
    raise SystemExit(main())
