#!/usr/bin/env python3
"""P0-8 PITR 工具链检查：核对 MySQL 8 mysqlbinlog 可用来源、HA MySQL 的 binlog 配置与 pitr_drill.sh 预检。

背景：官方 mysql:8.0（Oracle Linux minimal）镜像不包含 mysqlbinlog，
因此脚本支持 MYSQL_BINLOG_CLIENT_IMAGE（如 mysql:8.0-debian）+ docker cp 回退。
输出 gap-closure/pitr-tooling-check.txt（纯文本证据，不含凭据）。
"""

from __future__ import annotations

import argparse
import pathlib
import re
import shutil
import subprocess
import sys
from datetime import datetime, timezone

REPO_ROOT = pathlib.Path(__file__).resolve().parents[2]
SCRIPT_DIR = pathlib.Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))
import _drill_common as common  # noqa: E402


def run(cmd: list[str], timeout: int = 120) -> tuple[int, str]:
    proc = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8",
                          errors="replace", timeout=timeout)
    return proc.returncode, (proc.stdout + proc.stderr).strip()


def image_has_binary(image: str, binary: str) -> tuple[bool, str]:
    rc, text = run(["docker", "run", "--rm", image, binary, "--version"])
    return rc == 0, text[:300]


def main() -> int:
    common.configure_console()
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--image", default="mysql:8.0")
    ap.add_argument("--binlog-image", default="mysql:8.0-debian")
    ap.add_argument("--out", default="D:/agent-base-evidence/gap-closure/pitr-tooling-check.txt")
    args = ap.parse_args()
    out = pathlib.Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    lines: list[str] = []
    lines.append(f"# PITR tooling check @ {datetime.now(timezone.utc).strftime('%Y-%m-%dT%H:%M:%SZ')}")
    lines.append(f"server image: {args.image}")
    ok = True
    server_has_binlog = False
    for binary in ("mysqlbinlog", "mysqldump", "mysql"):
        rc, text = run(["docker", "run", "--rm", args.image, binary, "--version"])
        lines.append(f"[{args.image} {binary}] rc={rc} output={text[:300]}")
        if binary == "mysqlbinlog":
            server_has_binlog = rc == 0
        elif rc != 0:
            ok = False
    if not server_has_binlog:
        lines.append(f"[note] {args.image} 缺少 mysqlbinlog（官方 minimal 镜像已知行为），需要客户端镜像回退")

    binlog_source_ok = server_has_binlog
    if not server_has_binlog:
        rc_inspect, _ = run(["docker", "image", "inspect", args.binlog_image], timeout=30)
        if rc_inspect != 0:
            lines.append(f"[binlog image] {args.binlog_image} 本地不存在（可 docker pull {args.binlog_image}）")
        else:
            ok_img, text = image_has_binary(args.binlog_image, "mysqlbinlog")
            lines.append(f"[{args.binlog_image} mysqlbinlog] rc={0 if ok_img else 1} output={text[:300]}")
            if ok_img and re.search(r"Ver\s+8\.", text):
                binlog_source_ok = True
            else:
                lines.append(f"[binlog image] {args.binlog_image} 未提供 MySQL 8 mysqlbinlog")
        host_bin = shutil.which("mysqlbinlog")
        if host_bin:
            rc_h, text_h = run([host_bin, "--no-defaults", "--version"], timeout=30)
            lines.append(f"[host mysqlbinlog] path={host_bin} rc={rc_h} output={text_h[:200]}")
            if rc_h == 0 and re.search(r"Ver\s+8\.", text_h):
                binlog_source_ok = True
        else:
            lines.append("[host mysqlbinlog] not found")
    if not binlog_source_ok:
        ok = False

    compose = (REPO_ROOT / "docker-compose.ha.yml").read_text(encoding="utf-8", errors="replace")
    for needle in ("--log-bin", "binlog-format=ROW", "mysql:8.0"):
        present = needle in compose
        lines.append(f"[compose] contains {needle!r}: {present}")
        if needle in ("--log-bin", "binlog-format=ROW") and not present:
            ok = False
    pitr_script = (REPO_ROOT / "scripts" / "pitr_drill.sh").read_text(encoding="utf-8", errors="replace")
    has_preflight = "mysqlbinlog" in pitr_script and "preflight" in pitr_script.lower()
    has_fallback = "MYSQL_BINLOG_CLIENT_IMAGE" in pitr_script and "docker cp" in pitr_script
    lines.append(f"[pitr_drill.sh] mysqlbinlog preflight present: {has_preflight}")
    lines.append(f"[pitr_drill.sh] client image + docker cp fallback present: {has_fallback}")
    if not has_preflight or not has_fallback:
        ok = False
    lines.append(f"status: {'passed' if ok else 'failed'}")
    out.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print("\n".join(lines))
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
