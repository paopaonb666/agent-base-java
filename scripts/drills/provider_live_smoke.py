#!/usr/bin/env python3
"""P0-5 真实模型供应商最小 live smoke（脱敏证据）。

只对 .env 中已配置 key 的供应商发一次最小请求（/models 或 1 token chat），
记录 provider/model/status/latency/usage 摘要；不打印 key 与响应内容。
未配置 key 的供应商（Anthropic/Gemini）如实标注 skipped 及所需环境变量。
"""

from __future__ import annotations

import argparse
import json
import pathlib
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone

REPO_ROOT = pathlib.Path(__file__).resolve().parents[2]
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


def call_json(url: str, api_key: str, method: str = "GET", body: dict | None = None,
              timeout: float = 25.0) -> tuple[int, str, float]:
    data = json.dumps(body).encode("utf-8") if body is not None else None
    headers = {"Authorization": f"Bearer {api_key}", "Accept": "application/json"}
    if data is not None:
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=data, method=method, headers=headers)
    started = time.time()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            return resp.status, raw, round((time.time() - started) * 1000, 1)
    except urllib.error.HTTPError as exc:
        raw = exc.read().decode("utf-8", errors="replace")
        return exc.code, raw, round((time.time() - started) * 1000, 1)
    except Exception as exc:
        return 0, f"{type(exc).__name__}: {exc}", round((time.time() - started) * 1000, 1)


def call_anthropic_json(url: str, api_key: str, model: str, stream: bool,
                        timeout: float = 30.0) -> tuple[int, str, float]:
    body = {"model": model, "max_tokens": 16, "stream": stream,
            "messages": [{"role": "user", "content": "ping"}]}
    headers = {"x-api-key": api_key, "anthropic-version": "2023-06-01",
               "Content-Type": "application/json", "Accept": "text/event-stream" if stream else "application/json"}
    req = urllib.request.Request(url, data=json.dumps(body).encode("utf-8"), method="POST", headers=headers)
    started = time.time()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            return resp.status, raw, round((time.time() - started) * 1000, 1)
    except urllib.error.HTTPError as exc:
        raw = exc.read().decode("utf-8", errors="replace")
        return exc.code, raw, round((time.time() - started) * 1000, 1)
    except Exception as exc:
        return 0, f"{type(exc).__name__}: {exc}", round((time.time() - started) * 1000, 1)


def main() -> int:
    common.configure_console()
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--env-file", default=str(REPO_ROOT / ".env"))
    ap.add_argument("--out", default="D:/agent-base-evidence/gap-closure/provider-live-smoke.json")
    args = ap.parse_args()
    env = load_env(pathlib.Path(args.env_file))
    out_path = pathlib.Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    started = now_iso()
    report: dict = {"drill": "provider-live-smoke", "started_at": started, "providers": {}}

    provider = (env.get("LLM_PROVIDER") or "openai").strip().lower()
    base_url = (env.get("LLM_BASE_URL") or "").strip().rstrip("/")
    model = (env.get("LLM_MODEL") or "").strip()
    api_key = (env.get("LLM_API_KEY") or "").strip()
    if provider in ("openai", "openai-compatible", "deepseek") and api_key and base_url:
        entry: dict = {"configured": True, "provider": provider, "model": model,
                       "base_host": base_url.split("//")[-1].split("/")[0]}
        status, raw, latency = call_json(f"{base_url}/models", api_key)
        models_entry: dict = {"http": status, "latency_ms": latency}
        if status == 200:
            try:
                doc = json.loads(raw)
                models_entry["models_count"] = len(doc.get("data", []))
                models_entry["model_listed"] = any(
                    isinstance(m, dict) and m.get("id") == model for m in doc.get("data", []))
            except Exception:
                models_entry["parse_ok"] = False
        else:
            models_entry["error"] = raw[:200] if status else raw[:200]
        entry["models_probe"] = models_entry
        # 最小 chat（1 token）；失败如实记录，不打印内容
        chat_status, chat_raw, chat_latency = call_json(
            f"{base_url}/chat/completions", api_key, method="POST",
            body={"model": model, "messages": [{"role": "user", "content": "ping"}],
                  "max_tokens": 1, "stream": False}, timeout=30.0)
        chat_entry: dict = {"http": chat_status, "latency_ms": chat_latency}
        if chat_status == 200:
            try:
                doc = json.loads(chat_raw)
                usage = doc.get("usage") or {}
                chat_entry["usage"] = {
                    "prompt_tokens": usage.get("prompt_tokens"),
                    "completion_tokens": usage.get("completion_tokens"),
                    "total_tokens": usage.get("total_tokens"),
                }
                chat_entry["choices_count"] = len(doc.get("choices") or [])
            except Exception:
                chat_entry["parse_ok"] = False
        else:
            chat_entry["error"] = chat_raw[:200] if chat_status else chat_raw[:200]
        entry["chat_smoke"] = chat_entry
        entry["status"] = "passed" if status == 200 and chat_status == 200 else "failed"
        report["providers"][provider] = entry
    else:
        report["providers"][provider] = {
            "configured": False, "status": "skipped",
            "reason": "LLM_API_KEY/LLM_BASE_URL 未配置或 provider 非 OpenAI-compatible",
        }

    anthropic_key = (env.get("ANTHROPIC_API_KEY") or "").strip()
    deepseek_key = (env.get("LLM_API_KEY") or "").strip()
    deepseek_base = (env.get("LLM_BASE_URL") or "").strip()
    if anthropic_key:
        report["providers"]["anthropic"] = {
            "configured": True, "status": "configured_not_run",
            "reason": "ANTHROPIC_API_KEY 已配置但本脚本未发送请求（可按 DeepSeek 兼容路径或真实 Anthropic 端点补测）",
        }
    elif deepseek_key and "api.deepseek.com" in deepseek_base:
        # DeepSeek 官方提供 Anthropic Messages API 兼容端点：/anthropic/v1/messages
        compat_url = "https://api.deepseek.com/anthropic/v1/messages"
        compat_model = "deepseek-flash"
        entry = {"configured": True, "via": "deepseek-anthropic-compat",
                 "base_host": "api.deepseek.com", "model": compat_model}
        st, raw, latency = call_anthropic_json(compat_url, deepseek_key, compat_model, False)
        chat_entry: dict = {"http": st, "latency_ms": latency}
        if st == 200:
            try:
                doc = json.loads(raw)
                usage = doc.get("usage") or {}
                chat_entry["usage"] = {
                    "input_tokens": usage.get("input_tokens"),
                    "output_tokens": usage.get("output_tokens"),
                }
                chat_entry["content_types"] = [
                    c.get("type") for c in (doc.get("content") or []) if isinstance(c, dict)]
                chat_entry["stop_reason"] = doc.get("stop_reason")
            except Exception:
                chat_entry["parse_ok"] = False
        else:
            chat_entry["error"] = raw[:200] if st else raw[:200]
        entry["chat_smoke"] = chat_entry
        st_s, raw_s, latency_s = call_anthropic_json(compat_url, deepseek_key, compat_model, True)
        stream_entry: dict = {"http": st_s, "latency_ms": latency_s}
        if st_s == 200:
            types = []
            for block in raw_s.replace("\r\n", "\n").split("\n\n"):
                for line in block.split("\n"):
                    if line.startswith("data:"):
                        try:
                            ev = json.loads(line[5:].strip())
                            if isinstance(ev, dict) and ev.get("type"):
                                types.append(ev["type"])
                        except Exception:
                            pass
            stream_entry["event_count"] = len(types)
            stream_entry["event_types"] = sorted(set(types))
        else:
            stream_entry["error"] = raw_s[:200] if st_s else raw_s[:200]
        entry["stream_smoke"] = stream_entry
        entry["status"] = "passed" if st == 200 and st_s == 200 else "failed"
        report["providers"]["anthropic"] = entry
    else:
        report["providers"]["anthropic"] = {
            "configured": False, "status": "skipped",
            "reason": "缺少 ANTHROPIC_API_KEY，且 LLM_BASE_URL 非 DeepSeek（无法使用 Anthropic 兼容端点）",
        }
        report.setdefault("skipped_requirements", {})["anthropic"] = ["ANTHROPIC_API_KEY"]
    gemini_key = (env.get("GEMINI_API_KEY") or "").strip()
    report["providers"]["gemini"] = {
        "configured": bool(gemini_key),
        "status": "skipped" if not gemini_key else "configured_not_run",
        "reason": "缺少 GEMINI_API_KEY（G2 门禁）" if not gemini_key else "key 已配置但本脚本未发送请求",
    }
    if not anthropic_key and "anthropic" in report.get("skipped_requirements", {}):
        pass
    if not gemini_key:
        report.setdefault("skipped_requirements", {})["gemini"] = ["GEMINI_API_KEY"]
    overall = "passed" if all(
        p.get("status") in ("passed", "skipped", "configured_not_run")
        for p in report["providers"].values()) else "failed"
    report["status"] = overall
    report["finished_at"] = now_iso()
    out_path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({"status": overall, "providers": {
        k: {"status": v.get("status"), "chat_http": (v.get("chat_smoke") or {}).get("http"),
            "models_http": (v.get("models_probe") or {}).get("http")}
        for k, v in report["providers"].items()}, "out": str(out_path)}, ensure_ascii=False, indent=2))
    return 0 if overall == "passed" else 1


if __name__ == "__main__":
    raise SystemExit(main())
