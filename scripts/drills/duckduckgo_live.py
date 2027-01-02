#!/usr/bin/env python3
"""P0-4 DuckDuckGo 真实搜索探测编排（soak 完成后执行）。

运行 `DuckDuckGoLiveIntegrationTest`（DDG_LIVE=true），对
html.duckduckgo.com 做一次真实查询并如实记录结果/限流/网络错误；
证据写入 `D:/agent-base-evidence/gap-closure/duckduckgo-live.json`。
"""

from __future__ import annotations

import argparse
import json
import os
import pathlib
import shutil
import subprocess
import sys
import time


SCRIPT_DIR = pathlib.Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))
import _drill_common as common  # noqa: E402


def log(message: str) -> None:
    print(f"[ddg-drill] {message}", flush=True)


def find_mvn() -> str:
    for candidate in ("mvn", "mvn.cmd"):
        found = shutil.which(candidate)
        if found:
            return found
    default = pathlib.Path("C:/Program Files/Java/apache-maven-3.9.6/bin/mvn.cmd")
    if default.exists():
        return str(default)
    raise SystemExit("未找到 Maven（mvn/mvn.cmd）")


def main() -> int:
    common.configure_console()
    parser = argparse.ArgumentParser(description="DuckDuckGo 真实搜索探测")
    parser.add_argument("--evidence", default="D:/agent-base-evidence/gap-closure/duckduckgo-live.json")
    parser.add_argument("--log", default="D:/agent-base-evidence/gap-closure/duckduckgo-live-mvn.log")
    args = parser.parse_args()

    repo_root = pathlib.Path(__file__).resolve().parents[2]
    evidence = pathlib.Path(args.evidence)
    log_path = pathlib.Path(args.log)
    evidence.parent.mkdir(parents=True, exist_ok=True)
    log_path.parent.mkdir(parents=True, exist_ok=True)

    env = common.configure_java_env(os.environ.copy())
    env["DDG_LIVE"] = "true"
    env["DDG_EVIDENCE_OUT"] = str(evidence)
    cmd = [
        find_mvn(), "-o", "-B", "-Djacoco.skip=true", "-Dpit.skip=true",
        "-Dtest=DuckDuckGoLiveIntegrationTest",
        "-DfailIfNoTests=false", "-Dsurefire.failIfNoSpecifiedTests=false",
        "test",
    ]
    started = time.time()
    with log_path.open("w", encoding="utf-8", errors="replace") as log_file:
        proc = subprocess.run(cmd, cwd=str(repo_root), env=env,
                              stdout=log_file, stderr=subprocess.STDOUT)
    elapsed = round(time.time() - started, 1)
    log(f"Maven RC={proc.returncode}，耗时 {elapsed}s，日志 {log_path}")
    if proc.returncode != 0:
        log("Maven 输出尾部：\n" + log_path.read_text(encoding="utf-8", errors="replace")[-2500:])
        return proc.returncode
    if not evidence.exists():
        log("测试完成但未生成证据文件；请检查 DDG_EVIDENCE_OUT")
        return 6
    data = json.loads(evidence.read_text(encoding="utf-8"))
    log("证据摘要：" + json.dumps({
        "status": data.get("status"),
        "latency_ms": data.get("latency_ms"),
        "result_count": data.get("result_count"),
        "error_class": data.get("error_class"),
        "error": data.get("error"),
    }, ensure_ascii=False))
    # blocked_or_error / empty 也是如实证据（外部环境结果），不视为脚本失败
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
