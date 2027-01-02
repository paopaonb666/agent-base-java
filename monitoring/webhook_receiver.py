#!/usr/bin/env python3
"""Alertmanager webhook 接收/转发器（零第三方依赖）。

- POST /alerts 接收 Alertmanager webhook JSON，追加写入 --out JSONL；
- 可选 ALERT_FORWARD_WEBHOOK_URL 转发到真实 IM/Webhook 渠道；
  --forward-format raw|slack|feishu|dingtalk|text（默认 raw）；
- GET /health 返回接收计数；GET /notifications 返回最近 200 条记录。

本地可独立运行：
  python monitoring/webhook_receiver.py --port 19095 --out D:/agent-base-evidence/monitoring/alertmanager_notifications.jsonl
"""
from __future__ import annotations

import argparse
import json
import os
import threading
import time
import urllib.request
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

LOCK = threading.Lock()
STATE = {"received": 0, "forwarded": 0, "forward_failed": 0, "last_error": None}
OUT_PATH: Path | None = None
FORWARD_URL = ""
FORWARD_FORMAT = "raw"


def now_iso() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def summarize_payload(payload: dict) -> str:
    lines = []
    status = payload.get("status", "unknown")
    alerts = payload.get("alerts") or []
    lines.append(f"[Agent-base] {status} ({len(alerts)} alert(s))")
    for alert in alerts:
        labels = alert.get("labels") or {}
        annotations = alert.get("annotations") or {}
        name = labels.get("alertname", "unknown")
        severity = labels.get("severity", "-")
        instance = labels.get("instance", "-")
        summary = annotations.get("summary", "")
        lines.append(f"- {name} [{severity}] {instance}: {summary}")
    return "\n".join(lines)


def forward(payload: dict) -> tuple[bool, str]:
    if not FORWARD_URL:
        return True, "disabled"
    if FORWARD_FORMAT == "raw":
        body = payload
    elif FORWARD_FORMAT == "slack":
        body = {"text": summarize_payload(payload)}
    elif FORWARD_FORMAT == "feishu":
        body = {"msg_type": "text", "content": {"text": summarize_payload(payload)}}
    elif FORWARD_FORMAT == "dingtalk":
        body = {"msgtype": "text", "text": {"content": summarize_payload(payload)}}
    else:
        body = {"text": summarize_payload(payload)}
    data = json.dumps(body, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(FORWARD_URL, data=data, method="POST",
                                 headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=10) as resp:
            return 200 <= resp.status < 300, f"http {resp.status}"
    except Exception as exc:
        return False, f"{type(exc).__name__}: {exc}"


class Handler(BaseHTTPRequestHandler):
    def log_message(self, fmt: str, *args) -> None:
        print(f"[webhook] {now_iso()} {fmt % args}", flush=True)

    def _send(self, code: int, body: dict) -> None:
        raw = json.dumps(body, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_GET(self) -> None:  # noqa: N802
        if self.path.startswith("/health"):
            with LOCK:
                self._send(200, {"status": "ok", **STATE, "out": str(OUT_PATH)})
            return
        if self.path.startswith("/notifications"):
            rows = []
            if OUT_PATH and OUT_PATH.is_file():
                for line in OUT_PATH.read_text(encoding="utf-8").splitlines()[-200:]:
                    try:
                        rows.append(json.loads(line))
                    except Exception:
                        pass
            self._send(200, {"notifications": rows, "count": len(rows)})
            return
        self._send(404, {"error": "not_found"})

    def do_POST(self) -> None:  # noqa: N802
        if not self.path.startswith("/alerts"):
            self._send(404, {"error": "not_found"})
            return
        try:
            length = int(self.headers.get("Content-Length", "0"))
            raw = self.rfile.read(length)
            payload = json.loads(raw.decode("utf-8") or "{}")
        except Exception as exc:
            self._send(400, {"error": f"bad_json: {exc}"})
            return
        ok, detail = forward(payload)
        record = {
            "received_at": now_iso(),
            "status": payload.get("status"),
            "receiver": payload.get("receiver"),
            "alerts": [
                {
                    "status": a.get("status"),
                    "labels": a.get("labels"),
                    "annotations": a.get("annotations"),
                    "startsAt": a.get("startsAt"),
                    "endsAt": a.get("endsAt"),
                }
                for a in (payload.get("alerts") or [])
            ],
            "forward": {"enabled": bool(FORWARD_URL), "ok": ok, "detail": detail,
                        "format": FORWARD_FORMAT},
        }
        with LOCK:
            STATE["received"] += 1
            if FORWARD_URL:
                if ok:
                    STATE["forwarded"] += 1
                else:
                    STATE["forward_failed"] += 1
                    STATE["last_error"] = detail
            if OUT_PATH:
                OUT_PATH.parent.mkdir(parents=True, exist_ok=True)
                with OUT_PATH.open("a", encoding="utf-8") as fh:
                    fh.write(json.dumps(record, ensure_ascii=False) + "\n")
        print(f"[webhook] {record['received_at']} status={record['status']} "
              f"alerts={len(record['alerts'])} forward={detail}", flush=True)
        self._send(200, {"status": "ok", "received": True, "forward": detail})


def main() -> None:
    global OUT_PATH, FORWARD_URL, FORWARD_FORMAT
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=int(os.environ.get("WEBHOOK_PORT", "9095")))
    ap.add_argument("--out", default=os.environ.get("WEBHOOK_OUT", "/data/alerts.jsonl"))
    ap.add_argument("--forward-url", default=os.environ.get("ALERT_FORWARD_WEBHOOK_URL", ""))
    ap.add_argument("--forward-format", default=os.environ.get("ALERT_FORWARD_FORMAT", "raw"))
    args = ap.parse_args()
    OUT_PATH = Path(args.out)
    FORWARD_URL = args.forward_url.strip()
    FORWARD_FORMAT = args.forward_format.strip().lower() or "raw"
    server = ThreadingHTTPServer(("0.0.0.0", args.port), Handler)
    print(f"[webhook] listening :{args.port} out={OUT_PATH} forward="
          f"{'enabled' if FORWARD_URL else 'disabled'} format={FORWARD_FORMAT}", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
