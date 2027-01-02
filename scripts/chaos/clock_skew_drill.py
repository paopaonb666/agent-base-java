#!/usr/bin/env python3
"""P2-2 时钟漂移本地等价演练（不修改系统时钟，不打印密钥）。

1. 比较宿主机与运行中 API/MySQL 容器的 UTC epoch 偏移（Docker Desktop 同宿主
   时钟，预期接近 0；真多机需在第二台主机执行并比较 NTP 偏移）；
2. 使用 HMAC 签名分别以 0、窗口内、窗口外（过去/未来）时间戳访问只读端点，
   验证防重放时间窗按预期接受/拒绝；
3. 输出 gap-closure/clock-skew-drill.json（脱敏：仅偏移秒数/状态码）。

真多机/时钟漂移验收仍属 G3 门禁，本脚本只提供单机等价证据。
"""

from __future__ import annotations

import argparse
import hashlib
import hmac
import json
import pathlib
import secrets
import subprocess
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone

REPO_ROOT = pathlib.Path(__file__).resolve().parents[2]
SCRIPT_DIR = pathlib.Path(__file__).resolve().parent
if str(SCRIPT_DIR.parent / "drills") not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR.parent / "drills"))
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


def sign(secret: str, user: str, ts: int) -> dict[str, str]:
    nonce = secrets.token_hex(8)
    sig = hmac.new(secret.encode("utf-8"), f"{user}\n{ts}\n{nonce}".encode("utf-8"),
                   hashlib.sha256).hexdigest()
    return {"X-User-Id": user, "X-User-Timestamp": str(ts), "X-User-Nonce": nonce,
            "X-User-Sig": sig}


def call(base: str, headers: dict[str, str], timeout: float = 10.0) -> int:
    req = urllib.request.Request(base.rstrip("/") + "/v1/ops/status", headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return resp.status
    except urllib.error.HTTPError as exc:
        return exc.code
    except Exception:
        return 0


def container_epoch(container: str) -> int | None:
    try:
        proc = subprocess.run(["docker", "exec", container, "date", "+%s"],
                              capture_output=True, text=True, timeout=10)
        if proc.returncode == 0:
            return int(proc.stdout.strip())
    except Exception:
        pass
    return None


def main() -> int:
    common.configure_console()
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--base-url", default="http://127.0.0.1:18001")
    ap.add_argument("--env-file", default=str(REPO_ROOT / ".env"))
    ap.add_argument("--out", default="D:/agent-base-evidence/gap-closure/clock-skew-drill.json")
    ap.add_argument("--containers", default="agent-base-ha-api1-1,agent-base-ha-api2-1,agent-base-ha-mysql-1")
    args = ap.parse_args()
    env = load_env(pathlib.Path(args.env_file))
    secret = env.get("MEMORY_AUTH_SECRET", "").split(",")[0].strip()
    if not secret:
        raise SystemExit("clock_skew_drill: .env 缺少 MEMORY_AUTH_SECRET")
    window = int(env.get("MEMORY_AUTH_REPLAY_WINDOW_SECONDS", "300") or "300")
    out_path = pathlib.Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    host_epoch = int(time.time())
    offsets: dict[str, dict] = {}
    for container in [c.strip() for c in args.containers.split(",") if c.strip()]:
        ce = container_epoch(container)
        offsets[container] = {
            "reachable": ce is not None,
            "offset_seconds": (ce - host_epoch) if ce is not None else None,
        }
    checks: dict[str, dict] = {}
    failures: list[str] = []
    cases = [
        ("offset_zero", 0, 200),
        ("within_window_past", -(max(window, 1) - 30 if window > 30 else 0), 200),
        ("within_window_future", (max(window, 1) - 30 if window > 30 else 0), 200),
        ("outside_window_past", -(window + 120), 401),
        ("outside_window_future", window + 120, 401),
    ]
    for name, delta, expected in cases:
        st = call(args.base_url, sign(secret, f"clock-drill-{name}", host_epoch + delta))
        checks[name] = {"timestamp_offset_seconds": delta, "expected": expected, "status": st}
        if st != expected:
            failures.append(f"{name}: expected {expected}, got {st}")
    status = "passed" if not failures else "failed"
    report = {
        "drill": "clock-skew-local",
        "started_at": now_iso(),
        "target": args.base_url,
        "replay_window_seconds": window,
        "container_clock_offsets": offsets,
        "checks": checks,
        "failures": failures,
        "status": status,
        "finished_at": now_iso(),
        "note": "单机等价验证；真多机/真实 NTP 漂移属 G3 门禁",
    }
    out_path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({"status": status, "offsets": offsets, "checks": {
        k: {"expected": v["expected"], "status": v["status"]} for k, v in checks.items()},
        "failures": failures, "out": str(out_path)}, ensure_ascii=False, indent=2))
    return 0 if status == "passed" else 1


if __name__ == "__main__":
    raise SystemExit(main())
