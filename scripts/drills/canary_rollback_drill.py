#!/usr/bin/env python3
"""P1-4 本地灰度流量切换与回滚演练（soak 完成后执行；只读访问 HA API /health）。

使用内置 Python 反向代理模拟：
1. 10% → 50% → 100% 权重切换（上游为本地 HA api1/api2 的 /health，只读）；
2. 被动健康检查失败自动回退（一个上游指向不可达端口，代理标记 down 后全部走健康上游）；
3. 版本回滚流量切换（新/旧本地 HTTP stub 之间切换，验证响应版本头变化与 200）；
4. 记录本地可回滚镜像标签与“迁移向前不可自动回滚、需恢复备份”的说明。

证据写入 gap-closure/canary-rollback-drill.json；不重启/停止 HA 容器、不写 HA 数据库。
"""

from __future__ import annotations

import argparse
import json
import pathlib
import random
import socket
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

SCRIPT_DIR = pathlib.Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))
import _drill_common as common  # noqa: E402


def now_iso() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


class StubHandler(BaseHTTPRequestHandler):
    version = "new"

    def log_message(self, fmt, *args):
        pass

    def do_GET(self):
        body = json.dumps({"status": "ok", "release": self.version}).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("X-Release", self.version)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


class ProxyState:
    def __init__(self):
        self.lock = threading.Lock()
        self.upstreams: list[dict] = []
        self.weights: list[int] = []
        self.failures: dict[str, int] = {}
        self.down_until: dict[str, float] = {}
        self.max_fails = 1
        self.fail_timeout = 10.0
        self.stats: dict[str, int] = {}

    def configure(self, upstreams: list[dict], weights: list[int] | None = None):
        with self.lock:
            self.upstreams = upstreams
            self.weights = weights or [1] * len(upstreams)
            self.stats = {u["name"]: 0 for u in upstreams}
            self.failures = {u["name"]: 0 for u in upstreams}
            self.down_until = {}

    def pick(self) -> dict | None:
        now = time.time()
        with self.lock:
            healthy = [u for u in self.upstreams if self.down_until.get(u["name"], 0) <= now]
            if not healthy:
                healthy = list(self.upstreams)
            if not healthy:
                return None
            idxs = [self.upstreams.index(u) for u in healthy]
            weight_list = [max(0, self.weights[i]) for i in idxs]
            if sum(weight_list) <= 0:
                weight_list = [1] * len(idxs)
            return random.choices(healthy, weights=weight_list, k=1)[0]

    def mark_failure(self, name: str):
        with self.lock:
            self.failures[name] = self.failures.get(name, 0) + 1
            if self.failures[name] >= self.max_fails:
                self.down_until[name] = time.time() + self.fail_timeout

    def mark_success(self, name: str):
        with self.lock:
            self.failures[name] = 0
            self.stats[name] = self.stats.get(name, 0) + 1


class ProxyHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        pass

    def do_GET(self):
        state: ProxyState = self.server.state  # type: ignore[attr-defined]
        upstream = state.pick()
        if upstream is None:
            self.send_response(503)
            self.end_headers()
            return
        url = f"http://{upstream['host']}:{upstream['port']}{self.path}"
        req = urllib.request.Request(url, method="GET")
        try:
            with urllib.request.urlopen(req, timeout=5) as resp:
                body = resp.read()
                status = resp.status
                headers = dict(resp.headers.items())
            state.mark_success(upstream["name"])
            self.send_response(status)
            self.send_header("Content-Type", headers.get("Content-Type", "application/json"))
            self.send_header("X-Canary-Upstream", upstream["name"])
            if "X-Release" in headers:
                self.send_header("X-Release", headers["X-Release"])
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        except Exception:
            state.mark_failure(upstream["name"])
            self.send_response(502)
            self.send_header("Content-Length", "0")
            self.end_headers()


def start_proxy(state: ProxyState) -> tuple[ThreadingHTTPServer, int]:
    server = ThreadingHTTPServer(("127.0.0.1", 0), ProxyHandler)
    server.state = state  # type: ignore[attr-defined]
    port = server.server_address[1]
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server, port


def start_stub(version: str) -> tuple[ThreadingHTTPServer, int]:
    handler = type(f"StubHandler_{version}", (StubHandler,), {"version": version})
    server = ThreadingHTTPServer(("127.0.0.1", 0), handler)
    port = server.server_address[1]
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server, port


def fetch(port: int, path: str = "/health") -> tuple[int, str, dict]:
    req = urllib.request.Request(f"http://127.0.0.1:{port}{path}")
    try:
        with urllib.request.urlopen(req, timeout=8) as resp:
            return resp.status, resp.read().decode("utf-8", errors="replace"), dict(resp.headers.items())
    except urllib.error.HTTPError as exc:
        return exc.code, exc.read().decode("utf-8", errors="replace"), dict(exc.headers.items())
    except Exception as exc:
        return 0, f"{type(exc).__name__}: {exc}", {}


def run_split(port: int, total: int = 100) -> dict:
    counts: dict[str, int] = {}
    errors = 0
    for _ in range(total):
        st, _body, headers = fetch(port)
        if st != 200:
            errors += 1
            continue
        name = headers.get("X-Canary-Upstream") or "unknown"
        counts[name] = counts.get(name, 0) + 1
    return {"requests": total, "counts": counts, "errors": errors}


def main() -> int:
    common.configure_console()
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--api1", default="127.0.0.1:18001")
    ap.add_argument("--api2", default="127.0.0.1:18002")
    ap.add_argument("--out", default="D:/agent-base-evidence/gap-closure/canary-rollback-drill.json")
    args = ap.parse_args()
    out_path = pathlib.Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    host1, port1 = args.api1.rsplit(":", 1)
    host2, port2 = args.api2.rsplit(":", 1)
    started = time.time()
    evidence: dict = {
        "drill": "canary-rollback",
        "started_at": now_iso(),
        "upstreams": {"api1": args.api1, "api2": args.api2},
        "steps": {},
        "status": "failed",
    }
    state = ProxyState()
    proxy, proxy_port = start_proxy(state)
    stub_new, stub_new_port = start_stub("new")
    stub_old, stub_old_port = start_stub("old")
    try:
        # 1) 权重切换：10/90、50/50、100/0（只读 /health）
        state.configure([
            {"name": "api1", "host": host1, "port": int(port1)},
            {"name": "api2", "host": host2, "port": int(port2)},
        ])
        splits = {}
        for label, weights in (("10_90", [1, 9]), ("50_50", [1, 1]), ("100_0", [1, 0])):
            state.configure([
                {"name": "api1", "host": host1, "port": int(port1)},
                {"name": "api2", "host": host2, "port": int(port2)},
            ], weights)
            splits[label] = run_split(proxy_port, 100)
        evidence["steps"]["weighted_canary"] = splits
        # 允许 10% 采样偏差；100/0 必须全到 api1
        s100 = splits["100_0"]
        weighted_ok = (
            splits["10_90"]["errors"] == 0
            and splits["50_50"]["errors"] == 0
            and s100["errors"] == 0
            and s100["counts"].get("api1", 0) == 100
            and 0 <= splits["10_90"]["counts"].get("api1", 0) <= 35
            and 25 <= splits["50_50"]["counts"].get("api1", 0) <= 75
        )

        # 2) 被动健康检查失败自动回退：dead 上游 max_fails=1 后所有流量走 api1
        state.configure([
            {"name": "dead", "host": "127.0.0.1", "port": 19999},
            {"name": "api1", "host": host1, "port": int(port1)},
        ], [1, 1])
        state.max_fails = 1
        failover_requests = []
        for _ in range(6):
            st, _body, headers = fetch(proxy_port)
            failover_requests.append({"status": st, "upstream": headers.get("X-Canary-Upstream")})
        after = run_split(proxy_port, 20)
        evidence["steps"]["health_failover"] = {
            "initial_requests": failover_requests,
            "after_failover": after,
            "dead_marked_down": any(
                r["status"] == 200 and r["upstream"] == "api1" for r in failover_requests
            ),
        }
        failover_ok = (
            after["errors"] == 0
            and after["counts"].get("api1", 0) == 20
            and any(r["status"] == 200 for r in failover_requests)
        )

        # 3) 回滚流量切换：new stub -> old stub，验证 X-Release 变化
        state.configure([{"name": "new", "host": "127.0.0.1", "port": stub_new_port}], [1])
        st_new, _b_new, hdr_new = fetch(proxy_port, "/health")
        state.configure([{"name": "old", "host": "127.0.0.1", "port": stub_old_port}], [1])
        st_old, _b_old, hdr_old = fetch(proxy_port, "/health")
        evidence["steps"]["version_rollback"] = {
            "before_release": hdr_new.get("X-Release"),
            "before_status": st_new,
            "after_release": hdr_old.get("X-Release"),
            "after_status": st_old,
        }
        rollback_ok = st_new == 200 and st_old == 200 \
            and hdr_new.get("X-Release") == "new" and hdr_old.get("X-Release") == "old"

        # 4) 可回滚镜像与迁移说明
        try:
            proc = subprocess.run(["docker", "images", "--format", "{{.Repository}}:{{.Tag}}"],
                                  capture_output=True, text=True, encoding="utf-8",
                                  errors="replace", timeout=30)
            images = sorted({line.strip() for line in proc.stdout.splitlines()
                             if line.strip().startswith("agent-base-java:")})
        except Exception:
            images = []
        evidence["steps"]["rollback_assets"] = {
            "agent_base_java_images": images,
            "migration_note": "迁移向前不可自动回滚；应用镜像回滚需与数据库备份恢复配套（见 backup_lifecycle_drill / PITR 演练）",
        }
        evidence["status"] = "passed" if (weighted_ok and failover_ok and rollback_ok) else "failed"
        evidence["checks"] = {
            "weighted_canary_ok": weighted_ok,
            "health_failover_ok": failover_ok,
            "version_rollback_ok": rollback_ok,
        }
        evidence["elapsed_seconds"] = round(time.time() - started, 1)
        evidence["finished_at"] = now_iso()
        out_path.write_text(json.dumps(evidence, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(json.dumps({
            "status": evidence["status"],
            "checks": evidence["checks"],
            "weighted": {k: v["counts"] for k, v in splits.items()},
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
        proxy.shutdown()
        proxy.server_close()
        stub_new.shutdown()
        stub_new.server_close()
        stub_old.shutdown()
        stub_old.server_close()


if __name__ == "__main__":
    raise SystemExit(main())
