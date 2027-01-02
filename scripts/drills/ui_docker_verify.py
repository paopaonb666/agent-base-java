#!/usr/bin/env python3
"""P0-6 前端 UI Docker 镜像构建与运行检查（soak 完成后执行）。

在 D:/agent-base-ui 构建 agent-base-ui:verify（日志 gap-closure/ui-docker-build.log），
启动临时容器（127.0.0.1:13000）验证 / 与 /knowledge 返回 200 且页面含预期文案，
证据写 gap-closure/ui-docker-verify.json，随后停止容器。
"""

from __future__ import annotations

import argparse
import json
import pathlib
import shutil
import subprocess
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone

SCRIPT_DIR = pathlib.Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))
import _drill_common as common  # noqa: E402

UI_DIR = pathlib.Path("D:/agent-base-ui")
CONTAINER = "agent-base-ui-verify"


def now_iso() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def run(cmd: list[str], cwd: pathlib.Path | None = None, timeout: int = 900,
        log_path: pathlib.Path | None = None) -> tuple[int, str]:
    if log_path is not None:
        with log_path.open("w", encoding="utf-8", errors="replace") as handle:
            proc = subprocess.run(cmd, cwd=str(cwd) if cwd else None, stdout=handle,
                                  stderr=subprocess.STDOUT, timeout=timeout)
        return proc.returncode, ""
    proc = subprocess.run(cmd, cwd=str(cwd) if cwd else None, capture_output=True, text=True,
                          encoding="utf-8", errors="replace", timeout=timeout)
    return proc.returncode, (proc.stdout + proc.stderr).strip()


def fetch(url: str, timeout: float = 5.0) -> tuple[int, str]:
    try:
        with urllib.request.urlopen(url, timeout=timeout) as resp:
            return resp.status, resp.read().decode("utf-8", errors="replace")
    except urllib.error.HTTPError as exc:
        return exc.code, exc.read().decode("utf-8", errors="replace")
    except Exception as exc:
        return 0, f"{type(exc).__name__}: {exc}"


def main() -> int:
    common.configure_console()
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--ui-dir", default=str(UI_DIR))
    ap.add_argument("--image", default="agent-base-ui:verify")
    ap.add_argument("--port", type=int, default=13000)
    ap.add_argument("--build-log", default="D:/agent-base-evidence/gap-closure/ui-docker-build.log")
    ap.add_argument("--out", default="D:/agent-base-evidence/gap-closure/ui-docker-verify.json")
    args = ap.parse_args()

    ui_dir = pathlib.Path(args.ui_dir)
    build_log = pathlib.Path(args.build_log)
    out_path = pathlib.Path(args.out)
    build_log.parent.mkdir(parents=True, exist_ok=True)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    started = time.time()
    evidence: dict = {
        "drill": "ui-docker-verify",
        "started_at": now_iso(),
        "image": args.image,
        "status": "failed",
    }
    if shutil.which("docker") is None:
        evidence["error"] = "docker CLI 不可用"
        out_path.write_text(json.dumps(evidence, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(json.dumps(evidence, ensure_ascii=False, indent=2))
        return 2
    try:
        build_started = time.time()
        rc, _ = run(["docker", "build", "-t", args.image, "."], cwd=ui_dir, timeout=1500,
                    log_path=build_log)
        evidence["build_rc"] = rc
        evidence["build_seconds"] = round(time.time() - build_started, 1)
        evidence["build_log"] = str(build_log)
        if rc != 0:
            evidence["build_tail"] = build_log.read_text(encoding="utf-8", errors="replace")[-1500:]
            raise RuntimeError(f"docker build 失败 rc={rc}")

        run(["docker", "rm", "-f", CONTAINER], timeout=30)
        rc, out = run(["docker", "run", "-d", "--rm", "--name", CONTAINER,
                       "-p", f"127.0.0.1:{args.port}:3000", args.image], timeout=120)
        if rc != 0:
            raise RuntimeError(f"容器启动失败: {out[:300]}")
        evidence["container_started"] = True

        checks = {}
        deadline = time.time() + 60
        while time.time() < deadline:
            st, body = fetch(f"http://127.0.0.1:{args.port}/")
            if st == 200:
                checks["root"] = {"status": st, "len": len(body),
                                  "contains_title": "Agent 基座界面" in body}
                break
            time.sleep(1)
        if "root" not in checks:
            st, body = fetch(f"http://127.0.0.1:{args.port}/")
            checks["root"] = {"status": st, "error": body[:200]}
        st, body = fetch(f"http://127.0.0.1:{args.port}/knowledge")
        checks["knowledge"] = {"status": st, "len": len(body),
                               "contains_title": "知识库" in body}
        evidence["http_checks"] = checks
        rc, out = run(["docker", "inspect", "--format",
                       "{{.State.Status}} {{.Config.Image}} {{.Image}}", CONTAINER], timeout=30)
        evidence["container_inspect"] = out
        ok = (checks.get("root", {}).get("status") == 200
              and checks.get("knowledge", {}).get("status") == 200
              and checks.get("root", {}).get("contains_title") is True)
        evidence["status"] = "passed" if ok else "failed"
        evidence["elapsed_seconds"] = round(time.time() - started, 1)
        evidence["finished_at"] = now_iso()
        out_path.write_text(json.dumps(evidence, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(json.dumps({"status": evidence["status"], "build_rc": rc,
                          "build_seconds": evidence.get("build_seconds"),
                          "http_checks": checks, "out": str(out_path)}, ensure_ascii=False, indent=2))
        return 0 if ok else 1
    except Exception as exc:
        evidence["error"] = f"{type(exc).__name__}: {exc}"
        evidence["elapsed_seconds"] = round(time.time() - started, 1)
        evidence["finished_at"] = now_iso()
        out_path.write_text(json.dumps(evidence, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(json.dumps({"status": "failed", "error": evidence["error"], "out": str(out_path)},
                         ensure_ascii=False, indent=2))
        return 1
    finally:
        run(["docker", "rm", "-f", CONTAINER], timeout=30)


if __name__ == "__main__":
    raise SystemExit(main())
