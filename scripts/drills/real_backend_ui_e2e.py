#!/usr/bin/env python3
"""P0-6 真实后端 + 真实前端 E2E（不 mock API）。

启动隔离真实后端（memory checkpointer + 本地 LLM stub，见 real_backend_e2e.py）
后用 Playwright 跑 test/e2e/real-backend.spec.ts：创建会话 → 发送消息 →
审批暂停/批准继续 → 回放面板 → fork。证据写入
gap-closure/real-backend-ui-e2e.json 与 real-backend-ui-e2e.log。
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
from datetime import datetime, timezone

SCRIPT_DIR = pathlib.Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parents[1]
sys.path.insert(0, str(SCRIPT_DIR))
import real_backend_e2e as rb  # noqa: E402

UI_DIR = pathlib.Path("D:/agent-base-ui")


def now_iso() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def main() -> int:
    rb.common.configure_console()
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--jar", default=None)
    ap.add_argument("--out", default="D:/agent-base-evidence/gap-closure/real-backend-ui-e2e.json")
    ap.add_argument("--log", default="D:/agent-base-evidence/gap-closure/real-backend-ui-e2e.log")
    ap.add_argument("--backend-log", default="D:/agent-base-evidence/gap-closure/real-backend-ui-backend.log")
    args = ap.parse_args()

    jar = rb.find_jar(args.jar)
    port = rb.free_port()
    base = f"http://127.0.0.1:{port}"
    out_path = pathlib.Path(args.out)
    log_path = pathlib.Path(args.log)
    backend_log = pathlib.Path(args.backend_log)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    log_path.parent.mkdir(parents=True, exist_ok=True)
    started = time.time()
    evidence: dict = {
        "drill": "real-backend-ui-e2e",
        "started_at": now_iso(),
        "jar": jar.name,
        "backend_url": base,
        "steps": {},
        "status": "failed",
    }
    mock, mock_port = rb.start_mock_llm()
    backend = None
    try:
        backend = rb.start_backend(jar, mock_port, port, backend_log)
        healthy = rb.wait_health(base)
        evidence["steps"]["backend_health"] = {"ok": healthy, "url": base}
        if not healthy:
            raise RuntimeError(f"后端未在 90s 内就绪（日志 {backend_log}）")

        env = os.environ.copy()
        env["REAL_BACKEND_URL"] = base
        env.pop("PLAYWRIGHT_BASE_URL", None)
        pnpm_bin = shutil.which("pnpm") or shutil.which("pnpm.cmd") or "pnpm"
        cmd = [
            pnpm_bin, "exec", "playwright", "test", "test/e2e/real-backend.spec.ts",
            "--config=test/e2e/playwright.config.ts",
        ]
        started_ui = time.time()
        with log_path.open("w", encoding="utf-8", errors="replace") as log_file:
            proc = subprocess.run(cmd, cwd=str(UI_DIR), env=env, stdout=log_file,
                                  stderr=subprocess.STDOUT, timeout=600)
        evidence["steps"]["playwright"] = {
            "rc": proc.returncode,
            "seconds": round(time.time() - started_ui, 1),
            "log": str(log_path),
        }
        if proc.returncode != 0:
            tail = log_path.read_text(encoding="utf-8", errors="replace")[-1500:]
            evidence["playwright_tail"] = tail
            raise RuntimeError(f"Playwright 真实后端 E2E 失败 rc={proc.returncode}")
        evidence["elapsed_seconds"] = round(time.time() - started, 1)
        evidence["finished_at"] = now_iso()
        evidence["status"] = "passed"
        out_path.write_text(json.dumps(evidence, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(json.dumps({"status": "passed", "steps": evidence["steps"], "out": str(out_path)},
                         ensure_ascii=False, indent=2))
        return 0
    except Exception as exc:
        evidence["error"] = f"{type(exc).__name__}: {exc}"
        evidence["elapsed_seconds"] = round(time.time() - started, 1)
        evidence["finished_at"] = now_iso()
        out_path.write_text(json.dumps(evidence, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(json.dumps({"status": "failed", "error": evidence["error"], "steps": evidence["steps"],
                          "out": str(out_path)}, ensure_ascii=False, indent=2))
        return 1
    finally:
        if backend is not None:
            backend.terminate()
            try:
                backend.wait(timeout=10)
            except Exception:
                backend.kill()
            log_file = getattr(backend, "_capy_log_file", None)
            if log_file is not None:
                log_file.close()
        mock.shutdown()
        mock.server_close()


if __name__ == "__main__":
    raise SystemExit(main())
