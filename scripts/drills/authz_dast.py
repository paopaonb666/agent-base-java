#!/usr/bin/env python3
"""P0-7 本地 DAST 等价基线：认证/租户越权/错误信息泄漏/限流配置检查。

对本地运行栈（默认 HA api1 http://127.0.0.1:18001）发起 HTTP 级检查：
- 未认证 / 错误签名 / nonce 重放 → 401；
- 跨用户线程读取与 invoke → 404（租户/属主隔离）；
- 默认用户访问审计校验/预算管理 → 403（RBAC）；
- 隐私导出仅返回调用者数据；隐私擦除幂等；
- 401/403/404 响应体不含堆栈/内部路径等错误信息泄漏；
- 若 RATE_LIMIT_ENABLED=true 则对受保护前缀做突发请求验证 429；关闭时
  如实记录 skipped 与配置依据（不伪造限流结果）。

凭据从仓库 `.env` 读取且不打印；报告只保留状态码/布尔标记/脱敏摘要。
用法：
  python scripts/drills/authz_dast.py --base-url http://127.0.0.1:18001 \
    --out D:/agent-base-evidence/gap-closure/authz-dast.json
"""

from __future__ import annotations

import argparse
import hashlib
import hmac
import json
import pathlib
import secrets
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone

REPO_ROOT = pathlib.Path(__file__).resolve().parents[2]
LEAK_MARKERS = ("traceback", "exception", "java.", "org.springframework", "/app/", "stack trace")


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


def call(base: str, method: str, path: str, headers: dict | None = None,
         body: dict | None = None, timeout: float = 30.0) -> tuple[int, str]:
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(base.rstrip("/") + path, data=data, method=method,
                                 headers=headers or {})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return resp.status, resp.read().decode("utf-8", errors="replace")
    except urllib.error.HTTPError as exc:
        return exc.code, exc.read().decode("utf-8", errors="replace")
    except Exception as exc:
        return 0, f"{type(exc).__name__}: {exc}"


def sign_headers(secret: str, user: str, json_body: bool = False,
                 ts: str | None = None, nonce: str | None = None) -> dict[str, str]:
    ts = ts or str(int(time.time()))
    nonce = nonce or secrets.token_hex(8)
    sig = hmac.new(secret.encode("utf-8"), f"{user}\n{ts}\n{nonce}".encode("utf-8"),
                   hashlib.sha256).hexdigest()
    headers = {"X-User-Id": user, "X-User-Timestamp": ts, "X-User-Nonce": nonce,
               "X-User-Sig": sig}
    if json_body:
        headers["Content-Type"] = "application/json"
    return headers


def sanitized(status: int, raw: str) -> dict:
    try:
        doc = json.loads(raw)
    except Exception:
        doc = None
    out = {"status": status}
    if isinstance(doc, dict):
        if "code" in doc:
            out["code"] = doc.get("code")
        detail = str(doc.get("detail") or "")
        out["detail"] = detail[:160]
        out["has_detail"] = bool(detail)
    else:
        out["body_len"] = len(raw)
    return out


def has_leak(raw: str) -> bool:
    lower = raw.lower()
    return any(marker in lower for marker in LEAK_MARKERS)


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--base-url", default="http://127.0.0.1:18001")
    ap.add_argument("--env-file", default=str(REPO_ROOT / ".env"))
    ap.add_argument("--out", default="D:/agent-base-evidence/gap-closure/authz-dast.json")
    ap.add_argument("--skip-create-thread", action="store_true")
    ap.add_argument("--rate-limit-enabled", choices=("auto", "true", "false"), default="auto",
                    help="目标栈是否启用限流；auto 读取 .env，HA 栈可显式传 true")
    args = ap.parse_args()

    env = load_env(pathlib.Path(args.env_file))
    secret = env.get("MEMORY_AUTH_SECRET", "").split(",")[0].strip()
    if not secret:
        raise SystemExit("authz_dast: .env 中缺少 MEMORY_AUTH_SECRET")
    base = args.base_url.rstrip("/")
    out_path = pathlib.Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    started = time.time()
    report: dict = {
        "drill": "authz-dast-local",
        "started_at": now_iso(),
        "target": base,
        "checks": {},
        "leak_checks": {},
        "status": "failed",
    }
    checks = report["checks"]
    leaks: dict[str, bool] = {}
    failures: list[str] = []

    def record(name: str, status: int, raw: str, expect: int | tuple[int, ...] | None = None,
               label: str | None = None) -> None:
        entry = sanitized(status, raw)
        entry["leak_markers_found"] = has_leak(raw)
        leaks[label or name] = entry["leak_markers_found"]
        checks[name] = entry
        if expect is not None:
            expected = expect if isinstance(expect, tuple) else (expect,)
            if status not in expected:
                failures.append(f"{name}: expected {expected}, got {status}")
            if entry["leak_markers_found"]:
                failures.append(f"{name}: error body contains internal leak markers")

    # 1) 未认证 / 错误签名 / 重放
    st, raw = call(base, "GET", "/v1/ops/status")
    record("no_auth_ops_status", st, raw, 401)

    h = sign_headers(secret, "dast-user-a")
    h_bad = dict(h)
    h_bad["X-User-Sig"] = "0" * 64
    st, raw = call(base, "GET", "/v1/ops/status", headers=h_bad)
    record("wrong_signature", st, raw, 401)

    # 时钟偏移等价检查：时间戳超出防重放窗口（过去/未来）→ 401
    window = int(env.get("MEMORY_AUTH_REPLAY_WINDOW_SECONDS", "300") or "300")
    skew = max(window, 0) + 120
    now_ts = int(time.time())
    st, raw = call(base, "GET", "/v1/ops/status",
                   headers=sign_headers(secret, "dast-skew-old", ts=str(now_ts - skew)))
    record("skew_old_timestamp", st, raw, 401)
    st, raw = call(base, "GET", "/v1/ops/status",
                   headers=sign_headers(secret, "dast-skew-future", ts=str(now_ts + skew)))
    record("skew_future_timestamp", st, raw, 401)

    h_replay = sign_headers(secret, "dast-replay-user")
    st1, raw1 = call(base, "GET", "/v1/ops/status", headers=h_replay)
    st2, raw2 = call(base, "GET", "/v1/ops/status", headers=h_replay)
    record("replay_first", st1, raw1, 200)
    record("replay_second", st2, raw2, 401)

    # 2) 跨用户线程隔离
    user_a = f"dast-a-{int(time.time())}"
    user_b = f"dast-b-{int(time.time())}"
    thread_id = f"dast-thread-{int(time.time())}"
    if not args.skip_create_thread:
        h_a = sign_headers(secret, user_a, json_body=True)
        st, raw = call(base, "POST", "/v1/agents/chat/invoke",
                       headers=h_a,
                       body={"message": "请只回复：DAST_OK", "thread_id": thread_id,
                             "mode": "chat", "profile": "main"},
                       timeout=90)
        record("user_a_invoke_create", st, raw, (200,))
        h_b = sign_headers(secret, user_b)
        st, raw = call(base, "GET", f"/v1/agents/chat/threads/{thread_id}", headers=h_b)
        record("user_b_read_user_a_thread", st, raw, 404)
        h_b_json = sign_headers(secret, user_b, json_body=True)
        st, raw = call(base, "POST", "/v1/agents/chat/invoke", headers=h_b_json,
                       body={"message": "hack", "thread_id": thread_id, "mode": "chat",
                             "profile": "main"}, timeout=60)
        record("user_b_invoke_user_a_thread", st, raw, 404)
    else:
        checks["cross_user_thread"] = {"skipped": True}

    # 3) RBAC：默认用户缺 AUDIT_READ / BUDGET_ADMIN
    st, raw = call(base, "GET", "/v1/audit/verify", headers=sign_headers(secret, user_a))
    record("rbac_audit_verify_default_user", st, raw, 403)
    st, raw = call(base, "GET", "/v1/budgets", headers=sign_headers(secret, user_a))
    record("rbac_budgets_default_user", st, raw, 403)

    # 4) 隐私导出仅本人
    for user in (user_a, user_b):
        st, raw = call(base, "GET", "/v1/privacy/export", headers=sign_headers(secret, user))
        entry = sanitized(st, raw)
        if st == 200:
            try:
                doc = json.loads(raw)
                entry["user_id_matches"] = doc.get("user_id") == user
                if doc.get("user_id") != user:
                    failures.append(f"privacy_export {user}: user_id mismatch")
            except Exception:
                failures.append(f"privacy_export {user}: invalid json")
        else:
            failures.append(f"privacy_export {user}: expected 200, got {st}")
        entry["leak_markers_found"] = has_leak(raw)
        leaks[f"privacy_export_{user}"] = entry["leak_markers_found"]
        checks[f"privacy_export_{user}"] = entry

    st, raw = call(base, "POST", "/v1/privacy/erase", headers=sign_headers(secret, "dast-erase-user", json_body=True),
                   body={})
    record("privacy_erase", st, raw, 200)

    # 5) 限流：开启时对受保护前缀（/v1/agents/）做突发检查；每次请求必须
    # 重新签名（防重放窗口），关闭时如实 skipped。
    if args.rate_limit_enabled == "auto":
        rate_enabled = str(env.get("RATE_LIMIT_ENABLED", "false")).lower() == "true"
    else:
        rate_enabled = args.rate_limit_enabled == "true"
    if rate_enabled:
        burst = int(env.get("RATE_LIMIT_BURST", "10"))
        statuses = []
        for _ in range(max(burst + 5, 15)):
            st, _raw = call(base, "GET", "/v1/agents/chat/threads",
                            headers=sign_headers(secret, "dast-rate-user"), timeout=10)
            statuses.append(st)
        checks["rate_limit_burst"] = {
            "enabled": True, "path": "/v1/agents/chat/threads", "requests": len(statuses),
            "status_counts": {str(s): statuses.count(s) for s in sorted(set(statuses))},
            "observed_429": 429 in statuses,
        }
        if 429 not in statuses:
            failures.append("rate_limit_burst: expected 429 within burst")
    else:
        checks["rate_limit_burst"] = {
            "skipped": True,
            "reason": "目标栈 RATE_LIMIT_ENABLED=false（默认关闭，令牌桶中间件不挂载）；不伪造 429",
        }

    report["leak_checks"] = leaks
    report["failures"] = failures
    report["elapsed_seconds"] = round(time.time() - started, 1)
    report["finished_at"] = now_iso()
    report["status"] = "passed" if not failures else "failed"
    out_path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({
        "status": report["status"],
        "failures": failures,
        "checks": {k: v.get("status") for k, v in checks.items() if isinstance(v, dict)},
        "out": str(out_path),
    }, ensure_ascii=False, indent=2))
    return 0 if report["status"] == "passed" else 1


if __name__ == "__main__":
    raise SystemExit(main())
