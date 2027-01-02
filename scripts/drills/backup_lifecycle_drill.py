#!/usr/bin/env python3
"""P0-8 备份生命周期演练（一次性数据库，不触碰生产库/HA 库）。

覆盖：加密备份 + sha256/meta + 异地目录复制 → 校验通过 → 密钥轮换（旧备份
用旧密钥可解密、新密钥不可解旧备份、新备份用新密钥可解）→ 保留策略清理
过期备份 → 解密恢复校验数据一致性。临时密钥/备份目录演练后删除，证据只
保留文件名/计数/布尔结果（不含凭据或密钥内容）。

用法：
  python scripts/drills/backup_lifecycle_drill.py \
    --out D:/agent-base-evidence/gap-closure/backup-lifecycle-drill.json
"""

from __future__ import annotations

import argparse
import gzip
import hashlib
import json
import os
import pathlib
import secrets
import shutil
import subprocess
import sys
import tempfile
import time
from datetime import datetime, timezone

REPO_ROOT = pathlib.Path(__file__).resolve().parents[2]
BACKUP_SCRIPT = REPO_ROOT / "scripts" / "backup_mysql.sh"
SCRIPT_DIR = pathlib.Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))
import _drill_common as common  # noqa: E402


def now_iso() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def load_env(path: pathlib.Path) -> dict[str, str]:
    out: dict[str, str] = {}
    if not path.is_file():
        return out
    for raw in path.read_text(encoding="utf-8", errors="replace").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        key, value = key.strip(), value.strip()
        if len(value) >= 2 and value[0] == value[-1] and value[0] in ("'", '"'):
            value = value[1:-1]
        out[key] = value
    return out


def find_binary(name: str) -> str:
    found = shutil.which(name)
    if found:
        return found
    fallback = pathlib.Path(f"C:/Program Files/MySQL/MySQL Server 8.0/bin/{name}.exe")
    if fallback.is_file():
        return str(fallback)
    raise SystemExit(f"找不到 {name}（MySQL 客户端）")


def run(cmd: list[str], env: dict[str, str] | None = None, timeout: int = 300) -> tuple[int, str]:
    proc = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8",
                          errors="replace", timeout=timeout, env=env)
    return proc.returncode, (proc.stdout + proc.stderr).strip()


def mysql_exec(mysql_bin: str, host: str, port: str, user: str, password: str,
               sql: str, database: str | None = None) -> tuple[int, str]:
    env = os.environ.copy()
    env["MYSQL_PWD"] = password
    cmd = [mysql_bin, "-h", host, "-P", port, "-u", user, "--protocol=TCP", "-N", "-B", "-e", sql]
    if database:
        cmd.append(database)
    return run(cmd, env=env, timeout=120)


def main() -> int:
    common.configure_console()
    bash_bin = common.find_git_bash()
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--env-file", default=str(REPO_ROOT / ".env"))
    ap.add_argument("--out", default="D:/agent-base-evidence/gap-closure/backup-lifecycle-drill.json")
    ap.add_argument("--keep-temp", action="store_true")
    args = ap.parse_args()

    env_file = load_env(pathlib.Path(args.env_file))
    host = env_file.get("MYSQL_HOST", "127.0.0.1")
    port = env_file.get("MYSQL_PORT", env_file.get("CHECKPOINTER_MYSQL_PORT", "13306"))
    root_password = env_file.get("MYSQL_ROOT_PASSWORD", "")
    if root_password:
        user = "root"
        password = root_password
    else:
        user = env_file.get("MYSQL_USER", env_file.get("CHECKPOINTER_MYSQL_USER", "root"))
        password = env_file.get("MYSQL_PASSWORD") or env_file.get("CHECKPOINTER_MYSQL_PASSWORD", "")
    if not password:
        raise SystemExit("backup_lifecycle_drill: .env 缺少 MYSQL_ROOT_PASSWORD/MYSQL_PASSWORD")
    mysql_bin = find_binary("mysql")

    out_path = pathlib.Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    work_root = pathlib.Path("D:/capy-work") if pathlib.Path("D:/capy-work").exists() else pathlib.Path(tempfile.gettempdir())
    work_root.mkdir(parents=True, exist_ok=True)
    temp_dir = pathlib.Path(tempfile.mkdtemp(prefix="backup-drill-", dir=str(work_root)))
    backup_dir = temp_dir / "backups"
    offsite_dir = temp_dir / "offsite"
    backup_dir.mkdir()
    stamp = int(time.time())
    drill_db = f"agent_base_drill_bak_{stamp}"
    restore_db = f"agent_base_drill_bak_restore_{stamp}"
    started = time.time()
    evidence: dict = {
        "drill": "backup-lifecycle",
        "started_at": now_iso(),
        "server": f"{host}:{port}",
        "drill_database": drill_db,
        "status": "failed",
        "steps": {},
    }
    failures: list[str] = []

    def backup_env(key_file: pathlib.Path, keep_days: int) -> dict[str, str]:
        e = os.environ.copy()
        e.update({
            "MYSQL_HOST": host,
            "MYSQL_PORT": port,
            "MYSQL_USER": user,
            "MYSQL_PASSWORD": password,
            "MYSQL_DATABASE": drill_db,
            "BACKUP_DIR": backup_dir.as_posix(),
            "BACKUP_KEEP_DAYS": str(keep_days),
            "BACKUP_ENCRYPTION_KEY_FILE": key_file.as_posix(),
            "BACKUP_OFFSITE_DIR": offsite_dir.as_posix(),
            "BACKUP_PITR": "0",
        })
        return e

    def parse_backup_path(output: str) -> pathlib.Path | None:
        for line in output.splitlines():
            if line.startswith("backup written: "):
                return pathlib.Path(line[len("backup written: "):].strip())
        return None

    try:
        rc, text = mysql_exec(mysql_bin, host, port, user, password, "SELECT 1")
        if rc != 0:
            raise RuntimeError(f"MySQL 不可用（{host}:{port}）: {text[:200]}")
        rc_ddl, out_ddl = mysql_exec(mysql_bin, host, port, user, password,
                   f"DROP DATABASE IF EXISTS `{drill_db}`; CREATE DATABASE `{drill_db}` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;")
        if rc_ddl != 0:
            raise RuntimeError(f"创建演练库失败: {out_ddl[:200]}")
        rc_seed, out_seed = mysql_exec(mysql_bin, host, port, user, password,
                   "CREATE TABLE backup_probe (id INT PRIMARY KEY, note VARCHAR(64) NOT NULL); "
                   "INSERT INTO backup_probe VALUES (1, 'base-1'), (2, 'base-2'); "
                   "CREATE TABLE thread_index (id VARCHAR(64) PRIMARY KEY); "
                   "CREATE TABLE runs (id VARCHAR(64) PRIMARY KEY); "
                   "CREATE TABLE usage_records (id BIGINT PRIMARY KEY AUTO_INCREMENT);", drill_db)
        if rc_seed != 0:
            raise RuntimeError(f"初始化演练表失败: {out_seed[:200]}")

        key1 = temp_dir / "key1.txt"
        key2 = temp_dir / "key2.txt"
        key1.write_text(secrets.token_urlsafe(32) + "\n", encoding="utf-8")
        key2.write_text(secrets.token_urlsafe(32) + "\n", encoding="utf-8")
        for key in (key1, key2):
            try:
                key.chmod(0o600)
            except OSError:
                pass

        # 1) 首次加密备份 + 异地复制 + 校验
        rc1, out1 = run([bash_bin, BACKUP_SCRIPT.as_posix()], env=backup_env(key1, 7))
        b1 = parse_backup_path(out1)
        if rc1 != 0 or b1 is None or not b1.is_file():
            raise RuntimeError(f"备份 #1 失败 rc={rc1}: {out1[-300:]}")
        sha1 = (b1.parent / (b1.name + ".sha256")).read_text(encoding="utf-8").split()[0]
        actual_sha1 = hashlib.sha256(b1.read_bytes()).hexdigest()
        offsite1 = offsite_dir / b1.name
        verify1_rc, verify1_out = run([bash_bin, BACKUP_SCRIPT.as_posix(), "--verify", b1.as_posix()], env=backup_env(key1, 7))
        evidence["steps"]["initial_backup"] = {
            "file": b1.name,
            "size_bytes": b1.stat().st_size,
            "encrypted": b1.name.endswith(".enc"),
            "meta_present": (b1.parent / (b1.name + ".meta.json")).is_file(),
            "sha256_present": (b1.parent / (b1.name + ".sha256")).is_file(),
            "sha256_matches": sha1 == actual_sha1,
            "offsite_copy_present": offsite1.is_file() and offsite1.stat().st_size == b1.stat().st_size,
            "verify_rc": verify1_rc,
            "verify_ok": verify1_rc == 0,
        }
        if not (sha1 == actual_sha1 and offsite1.is_file() and verify1_rc == 0):
            failures.append("initial_backup checks failed")

        # 2) 密钥轮换：第二把密钥加密新备份
        time.sleep(1.2)
        rc2, out2 = run([bash_bin, BACKUP_SCRIPT.as_posix()], env=backup_env(key2, 7))
        b2 = parse_backup_path(out2)
        if rc2 != 0 or b2 is None or not b2.is_file():
            raise RuntimeError(f"备份 #2 失败 rc={rc2}: {out2[-300:]}")
        verify2_key2_rc, _ = run([bash_bin, BACKUP_SCRIPT.as_posix(), "--verify", b2.as_posix()], env=backup_env(key2, 7))
        verify1_key1_rc, _ = run([bash_bin, BACKUP_SCRIPT.as_posix(), "--verify", b1.as_posix()], env=backup_env(key1, 7))
        verify1_key2_rc, _ = run([bash_bin, BACKUP_SCRIPT.as_posix(), "--verify", b1.as_posix()], env=backup_env(key2, 7))
        evidence["steps"]["key_rotation"] = {
            "new_backup_file": b2.name,
            "new_backup_verify_with_new_key_rc": verify2_key2_rc,
            "old_backup_verify_with_old_key_rc": verify1_key1_rc,
            "old_backup_verify_with_new_key_rc": verify1_key2_rc,
            "old_backup_rejected_with_new_key": verify1_key2_rc != 0,
            "old_backup_still_readable_with_old_key": verify1_key1_rc == 0,
            "new_backup_readable_with_new_key": verify2_key2_rc == 0,
        }
        if not (verify1_key1_rc == 0 and verify2_key2_rc == 0 and verify1_key2_rc != 0):
            failures.append("key_rotation checks failed")

        # 3) 保留策略：旧文件 mtime 10 天前，第三次备份（KEEP_DAYS=7）后清理
        old_file = backup_dir / f"{drill_db}-20200101-000000.sql.gz.enc"
        old_file.write_bytes(b"expired")
        for suffix in ("", ".sha256", ".meta.json"):
            target = pathlib.Path(str(old_file) + suffix)
            if not target.exists():
                target.write_text("expired\n", encoding="utf-8")
            ten_days_ago = time.time() - 10 * 86400
            os.utime(target, (ten_days_ago, ten_days_ago))
        time.sleep(1.2)
        rc3, out3 = run([bash_bin, BACKUP_SCRIPT.as_posix()], env=backup_env(key2, 7))
        b3 = parse_backup_path(out3)
        if rc3 != 0 or b3 is None or not b3.is_file():
            raise RuntimeError(f"备份 #3 失败 rc={rc3}: {out3[-300:]}")
        evidence["steps"]["retention"] = {
            "keep_days": 7,
            "expired_backup_removed": not old_file.exists()
            and not pathlib.Path(str(old_file) + ".sha256").exists()
            and not pathlib.Path(str(old_file) + ".meta.json").exists(),
            "recent_backups_retained": b1.is_file() and b2.is_file() and b3.is_file(),
            "offsite_latest_present": (offsite_dir / b3.name).is_file(),
        }
        if not (evidence["steps"]["retention"]["expired_backup_removed"]
                and evidence["steps"]["retention"]["recent_backups_retained"]):
            failures.append("retention checks failed")

        # 4) 解密恢复校验：用 key2 解 b2 并导入临时恢复库
        decrypted = temp_dir / "restore.sql.gz"
        dec_rc, dec_out = run(["openssl", "enc", "-d", "-aes-256-cbc", "-pbkdf2", "-iter", "200000",
                               "-pass", f"file:{key2}", "-in", str(b2), "-out", str(decrypted)])
        if dec_rc != 0:
            raise RuntimeError(f"解密备份失败: {dec_out[:200]}")
        sql_bytes = gzip.decompress(decrypted.read_bytes())
        sql_file = temp_dir / "restore.sql"
        sql_file.write_bytes(sql_bytes)
        mysql_exec(mysql_bin, host, port, user, password,
                   f"DROP DATABASE IF EXISTS `{restore_db}`; CREATE DATABASE `{restore_db}` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;")
        env = os.environ.copy()
        env["MYSQL_PWD"] = password
        with sql_file.open("rb") as handle:
            proc = subprocess.run([mysql_bin, "-h", host, "-P", port, "-u", user, "--protocol=TCP", restore_db],
                                  stdin=handle, env=env, capture_output=True, timeout=300)
        rc_rows, rows = mysql_exec(mysql_bin, host, port, user, password,
                                   "SELECT COUNT(*), MAX(note) FROM backup_probe;", restore_db)
        evidence["steps"]["restore"] = {
            "import_rc": proc.returncode,
            "restore_ok": proc.returncode == 0 and rc_rows == 0 and rows.strip().startswith("2"),
            "restored_row_count": rows.strip().split("\t")[0] if rc_rows == 0 and rows else None,
        }
        if proc.returncode != 0 or rc_rows != 0 or not rows.strip().startswith("2"):
            failures.append("restore check failed")

        evidence["elapsed_seconds"] = round(time.time() - started, 1)
        evidence["finished_at"] = now_iso()
        evidence["failures"] = failures
        evidence["status"] = "passed" if not failures else "failed"
        out_path.write_text(json.dumps(evidence, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(json.dumps({
            "status": evidence["status"],
            "failures": failures,
            "steps": {k: {kk: vv for kk, vv in v.items() if isinstance(vv, (bool, int, str)) and "key" not in kk}
                      for k, v in evidence["steps"].items()},
            "out": str(out_path),
        }, ensure_ascii=False, indent=2))
        return 0 if evidence["status"] == "passed" else 1
    except Exception as exc:
        evidence["error"] = f"{type(exc).__name__}: {exc}"
        evidence["finished_at"] = now_iso()
        out_path.write_text(json.dumps(evidence, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(json.dumps({"status": "failed", "error": evidence["error"], "out": str(out_path)},
                         ensure_ascii=False, indent=2))
        return 1
    finally:
        mysql_exec(mysql_bin, host, port, user, password,
                   f"DROP DATABASE IF EXISTS `{drill_db}`; DROP DATABASE IF EXISTS `{restore_db}`;")
        if not args.keep_temp:
            shutil.rmtree(temp_dir, ignore_errors=True)


if __name__ == "__main__":
    raise SystemExit(main())
