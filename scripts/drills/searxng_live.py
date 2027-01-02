#!/usr/bin/env python3
"""P0-4 SearXNG 本地真实联调编排（soak 完成后执行）。

启动一次性 `searxng/searxng` 容器（临时端口 + 挂载 scripts/drills/searxng/settings.yml，
启用 json 格式），等待就绪后以 SEARXNG_BASE_URL 注入运行
`SearxngLiveIntegrationTest`，证据写入 `D:/agent-base-evidence/gap-closure/searxng-live.json`。
不修改生产 `.env`，不触碰 `agent-base-ha` 栈。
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
import urllib.error
import urllib.request

SCRIPT_DIR = pathlib.Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))
import _drill_common as common  # noqa: E402

CONTAINER_NAME = "agent-base-searxng-drill"


def log(message: str) -> None:
    print(f"[searxng-drill] {message}", flush=True)


def find_mvn() -> str:
    for candidate in ("mvn", "mvn.cmd"):
        found = shutil.which(candidate)
        if found:
            return found
    default = pathlib.Path("C:/Program Files/Java/apache-maven-3.9.6/bin/mvn.cmd")
    if default.exists():
        return str(default)
    raise SystemExit("未找到 Maven（mvn/mvn.cmd）")


def http_status(url: str, timeout: float = 3.0) -> int:
    try:
        with urllib.request.urlopen(url, timeout=timeout) as resp:
            return resp.status
    except urllib.error.HTTPError as exc:
        return exc.code
    except Exception:
        return 0


def wait_ready(port: int, timeout_seconds: float = 90.0) -> bool:
    deadline = time.time() + timeout_seconds
    probe = f"http://127.0.0.1:{port}/search?q=ping&format=json"
    health = f"http://127.0.0.1:{port}/healthz"
    while time.time() < deadline:
        if http_status(health) == 200 or http_status(probe) == 200:
            return True
        time.sleep(2.0)
    return False


def main() -> int:
    common.configure_console()
    parser = argparse.ArgumentParser(description="SearXNG 本地真实联调")
    parser.add_argument("--port", type=int, default=18888)
    parser.add_argument("--image", default="searxng/searxng:latest")
    parser.add_argument("--evidence", default="D:/agent-base-evidence/gap-closure/searxng-live.json")
    parser.add_argument("--log", default="D:/agent-base-evidence/gap-closure/searxng-live-mvn.log")
    parser.add_argument("--keep-container", action="store_true")
    args = parser.parse_args()

    repo_root = pathlib.Path(__file__).resolve().parents[2]
    settings_dir = (repo_root / "scripts" / "drills" / "searxng").resolve()
    evidence = pathlib.Path(args.evidence)
    log_path = pathlib.Path(args.log)
    evidence.parent.mkdir(parents=True, exist_ok=True)
    log_path.parent.mkdir(parents=True, exist_ok=True)

    if shutil.which("docker") is None:
        log("未找到 docker CLI")
        return 2

    inspect = subprocess.run(
        ["docker", "image", "inspect", args.image],
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    if inspect.returncode != 0:
        log(f"本地无镜像 {args.image}，开始 docker pull（可能需要数分钟）")
        pull = subprocess.run(["docker", "pull", args.image])
        if pull.returncode != 0:
            log("docker pull 失败；请检查网络或本地镜像")
            return 3

    subprocess.run(["docker", "rm", "-f", CONTAINER_NAME],
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    run_cmd = [
        "docker", "run", "-d", "--rm", "--name", CONTAINER_NAME,
        "-p", f"127.0.0.1:{args.port}:8080",
        "-v", f"{settings_dir.as_posix()}:/etc/searxng:rw",
        args.image,
    ]
    log(f"启动容器：{args.image} -> 127.0.0.1:{args.port}")
    created = subprocess.run(run_cmd, capture_output=True, text=True, encoding="utf-8", errors="replace")
    if created.returncode != 0:
        log("容器启动失败：" + (created.stderr or created.stdout).strip()[:500])
        return 4

    try:
        if not wait_ready(args.port):
            logs = subprocess.run(["docker", "logs", "--tail", "40", CONTAINER_NAME],
                                  capture_output=True, text=True, encoding="utf-8", errors="replace")
            log("SearXNG 未在 90s 内就绪；容器日志尾部：\n" + (logs.stdout + logs.stderr)[-1500:])
            return 5
        log("SearXNG 已就绪，运行 SearxngLiveIntegrationTest")
        env = common.configure_java_env(os.environ.copy())
        env["SEARXNG_BASE_URL"] = f"http://127.0.0.1:{args.port}"
        env["SEARXNG_EVIDENCE_OUT"] = str(evidence)
        env["REQUIRE_SEARXNG_IT"] = "true"
        cmd = [
            find_mvn(), "-o", "-B", "-Djacoco.skip=true", "-Dpit.skip=true",
            "-Dtest=SearxngLiveIntegrationTest",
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
            tail = log_path.read_text(encoding="utf-8", errors="replace")[-2500:]
            log("Maven 输出尾部：\n" + tail)
            return proc.returncode
        if not evidence.exists():
            log("测试通过但未生成证据文件；请检查 SEARXNG_EVIDENCE_OUT")
            return 6
        data = json.loads(evidence.read_text(encoding="utf-8"))
        log("证据摘要：" + json.dumps({
            "status": data.get("status"),
            "live_result_count": data.get("live_result_count"),
            "live_latency_ms": data.get("live_latency_ms"),
            "error_500_mapped": data.get("error_500_mapped"),
            "timeout_mapped": data.get("timeout_mapped"),
            "bad_json_rejected": data.get("bad_json_rejected"),
            "engine_fallback_switched": data.get("engine_fallback_switched"),
        }, ensure_ascii=False))
        return 0 if data.get("status") == "passed" else 7
    finally:
        if not args.keep_container:
            subprocess.run(["docker", "rm", "-f", CONTAINER_NAME],
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            log("已清理演练容器")


if __name__ == "__main__":
    raise SystemExit(main())
