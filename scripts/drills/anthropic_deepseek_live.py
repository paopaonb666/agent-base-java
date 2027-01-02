#!/usr/bin/env python3
"""P1-2 补充 live smoke：用 DeepSeek 的 Anthropic Messages API 兼容端点
（https://api.deepseek.com/anthropic）验证真实 Java AnthropicAdapter 的
非流式/流式链路与 /v1/agents/chat/invoke SSE 收口。

不打印 key；证据只保留状态码/耗时/事件类型/usage/长度。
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

SCRIPT_DIR = pathlib.Path(__file__).resolve().parent
REPO_ROOT = pathlib.Path(__file__).resolve().parents[2]
sys.path.insert(0, str(SCRIPT_DIR))
import _drill_common as common  # noqa: E402
import real_backend_e2e as rb  # noqa: E402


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


def start_backend(jar: pathlib.Path, port: int, log_path: pathlib.Path,
                   api_key: str) -> tuple[subprocess.Popen, pathlib.Path]:
    env = common.configure_java_env(os.environ.copy())
    env.update({
        "LLM_PROVIDER": "anthropic",
        "LLM_API_KEY": api_key,
        "LLM_BASE_URL": "https://api.deepseek.com/anthropic",
        "LLM_MODEL": "deepseek-flash",
        "LLM_REQUEST_TIMEOUT_SECONDS": "90",
        "CHECKPOINTER_BACKEND": "memory",
        "REDIS_ENABLED": "false",
        "MEMORY_ENABLED": "false",
        "TOOL_APPROVAL_MODE": "off",
        "ENV": "development",
        "MEMORY_AUTH_SECRET": "",
    })
    log_path.parent.mkdir(parents=True, exist_ok=True)
    log_file = log_path.open("w", encoding="utf-8", errors="replace")
    jdk = env.get("JAVA_HOME", "")
    java_bin = str(pathlib.Path(jdk) / "bin" / ("java.exe" if os.name == "nt" else "java")) if jdk else "java"
    if not pathlib.Path(java_bin).is_file():
        java_bin = "java"
    cwd_dir = pathlib.Path(tempfile.mkdtemp(prefix="anthropic-deepseek-live-", dir="D:/capy-work"))
    proc = subprocess.Popen([java_bin, "-jar", str(jar), f"--server.port={port}"],
                            cwd=str(cwd_dir), env=env, stdout=log_file, stderr=subprocess.STDOUT)
    proc._capy_log_file = log_file  # type: ignore[attr-defined]
    return proc, cwd_dir


def main() -> int:
    common.configure_console()
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--env-file", default=str(REPO_ROOT / ".env"))
    ap.add_argument("--jar", default=None)
    ap.add_argument("--out", default="D:/agent-base-evidence/gap-closure/anthropic-deepseek-compat-adapter-live.json")
    ap.add_argument("--log", default="D:/agent-base-evidence/gap-closure/anthropic-deepseek-compat-adapter-live.log")
    args = ap.parse_args()
    env = load_env(pathlib.Path(args.env_file))
    api_key = (env.get("LLM_API_KEY") or "").strip()
    if not api_key:
        raise SystemExit("缺少 LLM_API_KEY（无法测试 DeepSeek Anthropic 兼容端点）")
    jar = rb.find_jar(args.jar)
    port = rb.free_port()
    base = f"http://127.0.0.1:{port}"
    out_path = pathlib.Path(args.out)
    log_path = pathlib.Path(args.log)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    started = time.time()
    evidence: dict = {"drill": "anthropic-deepseek-compat-adapter-live", "started_at": now_iso(),
                      "provider": "anthropic", "via": "deepseek-anthropic-compat",
                      "base_host": "api.deepseek.com", "model": "deepseek-flash",
                      "status": "failed"}
    proc = None
    cwd_dir = None
    try:
        proc, cwd_dir = start_backend(jar, port, log_path, api_key)
        if not rb.wait_health(base, timeout=90):
            raise RuntimeError(f"后端未就绪（日志 {log_path}）")
        stamp = int(time.time())
        thread_id = f"anthropic-live-{stamp}"
        t0 = time.time()
        st, raw = rb.http_request(base, "POST", "/v1/agents/chat/invoke", body={
            "message": "请只回复：ANTHROPIC_COMPAT_OK", "thread_id": thread_id,
            "mode": "chat", "profile": "main",
        }, headers={"X-Request-ID": f"req-anthropic-live-{stamp}"}, timeout=120)
        events = rb.parse_sse(raw)
        types = [str(e.get("type")) for e in events]
        done = next((e for e in reversed(events) if e.get("type") == "done"), {})
        deltas = "".join(str(e.get("content") or "") for e in events if e.get("type") == "delta")
        run_id = done.get("run_id")
        evidence["invoke"] = {
            "status": st, "latency_ms": round((time.time() - t0) * 1000, 1),
            "event_count": len(events), "event_types": sorted(set(types)),
            "termination": done.get("termination"), "run_id": run_id,
            "delta_len": len(deltas), "contains_marker": "ANTHROPIC_COMPAT_OK" in deltas,
        }
        if st != 200 or done.get("termination") != "done":
            raise RuntimeError(f"Anthropic 兼容流式调用失败: status={st} done={done} types={types}")
        if run_id:
            st_r, raw_r = rb.http_request(base, "GET", f"/v1/runs/{run_id}/replay", timeout=30)
            try:
                replay = json.loads(raw_r)
            except Exception:
                replay = {}
            evidence["replay"] = {
                "status": st_r, "events": len(replay.get("events") or []),
                "usage": len(replay.get("usage") or []),
                "has_run": isinstance(replay.get("run"), dict),
            }
        evidence["elapsed_seconds"] = round(time.time() - started, 1)
        evidence["finished_at"] = now_iso()
        evidence["status"] = "passed"
        out_path.write_text(json.dumps(evidence, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(json.dumps({"status": "passed", "invoke": evidence["invoke"],
                          "replay": evidence.get("replay"), "out": str(out_path)},
                         ensure_ascii=False, indent=2))
        return 0
    except Exception as exc:
        evidence["error"] = f"{type(exc).__name__}: {exc}"
        evidence["elapsed_seconds"] = round(time.time() - started, 1)
        evidence["finished_at"] = now_iso()
        out_path.write_text(json.dumps(evidence, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(json.dumps({"status": "failed", "error": evidence["error"],
                          "steps": {k: v for k, v in evidence.items() if k not in ("drill", "started_at")},
                          "out": str(out_path)}, ensure_ascii=False, indent=2))
        return 1
    finally:
        if proc is not None:
            proc.terminate()
            try:
                proc.wait(timeout=10)
            except Exception:
                proc.kill()
            lf = getattr(proc, "_capy_log_file", None)
            if lf is not None:
                lf.close()
        if cwd_dir is not None:
            shutil.rmtree(cwd_dir, ignore_errors=True)


if __name__ == "__main__":
    raise SystemExit(main())
