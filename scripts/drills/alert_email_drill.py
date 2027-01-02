#!/usr/bin/env python3
"""P0-8 告警邮件本地闭环演练（Alertmanager 临时容器 → 本地 SMTP 捕获）。

不依赖外部邮件服务：用 Python 标准库起一个最小 SMTP 接收器，启动一次性
Alertmanager 容器（prom/alertmanager:v0.27.0，临时端口 + 临时配置，邮件
receiver 指向 host.docker.internal:<smtp_port>），经 Alertmanager v2 API
注入测试告警，确认 SMTP 收到包含 alertname 的邮件后停止容器并清理配置。
证据只保留主题/收发件人/延迟/计数，不含凭据。

用法：
  python scripts/drills/alert_email_drill.py \
    --out D:/agent-base-evidence/gap-closure/alert-email-drill.json
"""

from __future__ import annotations

import argparse
import email
import email.policy
import json
import pathlib
import shutil
import socket
import subprocess
import threading
import time
import urllib.request
from datetime import datetime, timezone

ALERTMANAGER_IMAGE = "prom/alertmanager:v0.27.0"
CONTAINER_NAME = "agent-base-alertmanager-email-drill"


def now_iso() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


class SmtpCapture:
    def __init__(self) -> None:
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.sock.bind(("0.0.0.0", 0))
        self.sock.listen(5)
        self.port = self.sock.getsockname()[1]
        self.messages: list[bytes] = []
        self.lock = threading.Lock()
        self.stop_event = threading.Event()
        self.thread = threading.Thread(target=self._serve, daemon=True)

    def start(self) -> None:
        self.thread.start()

    def _serve(self) -> None:
        self.sock.settimeout(1.0)
        while not self.stop_event.is_set():
            try:
                conn, _addr = self.sock.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            threading.Thread(target=self._handle, args=(conn,), daemon=True).start()

    def _handle(self, conn: socket.socket) -> None:
        try:
            conn.settimeout(10)
            conn.sendall(b"220 drill.local ESMTP\r\n")
            reader = conn.makefile("rb")
            while True:
                line = reader.readline()
                if not line:
                    break
                upper = line.strip().upper()
                if upper.startswith(b"EHLO"):
                    conn.sendall(b"250-drill.local\r\n250 SIZE 10485760\r\n")
                elif upper.startswith(b"HELO"):
                    conn.sendall(b"250 OK\r\n")
                elif upper.startswith((b"MAIL FROM", b"RCPT TO", b"RSET", b"NOOP")):
                    conn.sendall(b"250 OK\r\n")
                elif upper.startswith(b"DATA"):
                    conn.sendall(b"354 End data with <CR><LF>.<CR><LF>\r\n")
                    chunks: list[bytes] = []
                    while True:
                        data_line = reader.readline()
                        if not data_line or data_line in (b".\r\n", b".\n"):
                            break
                        if data_line.startswith(b".."):
                            data_line = data_line[1:]
                        chunks.append(data_line)
                    with self.lock:
                        self.messages.append(b"".join(chunks))
                    conn.sendall(b"250 OK queued\r\n")
                elif upper.startswith(b"QUIT"):
                    conn.sendall(b"221 Bye\r\n")
                    break
                else:
                    conn.sendall(b"250 OK\r\n")
        except OSError:
            pass
        finally:
            try:
                conn.close()
            except OSError:
                pass

    def close(self) -> None:
        self.stop_event.set()
        try:
            self.sock.close()
        except OSError:
            pass


def http_json(url: str, method: str = "GET", body: object | None = None,
              timeout: float = 10.0) -> tuple[int, str]:
    data = json.dumps(body).encode("utf-8") if body is not None else None
    headers = {"Content-Type": "application/json"} if body is not None else {}
    req = urllib.request.Request(url, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return resp.status, resp.read().decode("utf-8", errors="replace")
    except Exception as exc:
        return 0, f"{type(exc).__name__}: {exc}"


def run(cmd: list[str], timeout: int = 120) -> tuple[int, str]:
    proc = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8",
                          errors="replace", timeout=timeout)
    return proc.returncode, (proc.stdout + proc.stderr).strip()


def parse_mail(raw: bytes) -> dict:
    msg = email.message_from_bytes(raw, policy=email.policy.default)
    subject = str(msg.get("Subject") or "")
    sender = str(msg.get("From") or "")
    recipient = str(msg.get("To") or "")
    body = ""
    if msg.is_multipart():
        for part in msg.walk():
            if part.get_content_type() in ("text/plain", "text/html"):
                try:
                    body += str(part.get_content())
                except Exception:
                    pass
    else:
        try:
            body = str(msg.get_content())
        except Exception:
            body = ""
    return {"subject": subject, "from": sender, "to": recipient, "body_excerpt": body[:600]}


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--out", default="D:/agent-base-evidence/gap-closure/alert-email-drill.json")
    args = ap.parse_args()

    out_path = pathlib.Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    work_root = pathlib.Path("D:/capy-work") if pathlib.Path("D:/capy-work").exists() else pathlib.Path(".")
    work_root.mkdir(parents=True, exist_ok=True)
    temp_dir = pathlib.Path(work_root / f"alert-email-drill-{int(time.time())}")
    temp_dir.mkdir(parents=True, exist_ok=True)
    started = time.time()
    evidence: dict = {
        "drill": "alert-email-local",
        "started_at": now_iso(),
        "alertmanager_image": ALERTMANAGER_IMAGE,
        "status": "failed",
    }
    smtp = SmtpCapture()
    container_started = False
    try:
        if shutil.which("docker") is None:
            raise RuntimeError("docker CLI 不可用")
        rc, _ = run(["docker", "image", "inspect", ALERTMANAGER_IMAGE], timeout=30)
        if rc != 0:
            raise RuntimeError(f"本地缺少 Alertmanager 镜像 {ALERTMANAGER_IMAGE}")
        smtp.start()
        am_port = free_port()
        evidence["smtp_port"] = smtp.port
        evidence["alertmanager_port"] = am_port
        config = f"""global:
  resolve_timeout: 5m
  smtp_smarthost: 'host.docker.internal:{smtp.port}'
  smtp_from: 'alertmanager@drill.local'
  smtp_require_tls: false
route:
  receiver: email-drill
  group_by: ['alertname']
  group_wait: 1s
  group_interval: 5s
  repeat_interval: 1h
receivers:
  - name: email-drill
    email_configs:
      - to: 'oncall@drill.local'
        send_resolved: false
"""
        (temp_dir / "alertmanager.yml").write_text(config, encoding="utf-8")
        run(["docker", "rm", "-f", CONTAINER_NAME], timeout=30)
        rc, out = run([
            "docker", "run", "-d", "--rm", "--name", CONTAINER_NAME,
            "--add-host", "host.docker.internal:host-gateway",
            "-p", f"127.0.0.1:{am_port}:9093",
            "-v", f"{temp_dir.resolve().as_posix()}:/etc/alertmanager:ro",
            ALERTMANAGER_IMAGE,
            "--config.file=/etc/alertmanager/alertmanager.yml",
            "--storage.path=/tmp/alertmanager",
        ], timeout=120)
        if rc != 0:
            raise RuntimeError(f"Alertmanager 容器启动失败: {out[:300]}")
        container_started = True

        ready = False
        for _ in range(30):
            st, _body = http_json(f"http://127.0.0.1:{am_port}/-/ready", timeout=3)
            if st == 200:
                ready = True
                break
            time.sleep(1)
        evidence["alertmanager_ready"] = ready
        if not ready:
            raise RuntimeError("Alertmanager 未在 30s 内就绪")

        alert = [{
            "labels": {
                "alertname": "AgentBaseDrillEmail",
                "severity": "critical",
                "service": "agent-base-drill",
                "instance": "drill-1",
            },
            "annotations": {
                "summary": "P0-8 alert email drill",
                "description": "local SMTP capture verification",
            },
            "startsAt": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        }]
        st, body = http_json(f"http://127.0.0.1:{am_port}/api/v2/alerts", method="POST", body=alert)
        evidence["alert_post_status"] = st
        if st not in (200, 202):
            raise RuntimeError(f"Alertmanager 注入告警失败: HTTP {st} {body[:200]}")

        deadline = time.time() + 45
        while time.time() < deadline:
            with smtp.lock:
                if smtp.messages:
                    break
            time.sleep(0.5)
        with smtp.lock:
            messages = list(smtp.messages)
        evidence["smtp_received_count"] = len(messages)
        if messages:
            parsed = parse_mail(messages[0])
            combined = (parsed["subject"] + "\n" + parsed["body_excerpt"])
            evidence["email"] = {
                "subject": parsed["subject"],
                "from": parsed["from"],
                "to": parsed["to"],
                "contains_alertname": "AgentBaseDrillEmail" in combined,
                "body_excerpt": parsed["body_excerpt"][:300],
            }
            evidence["status"] = "passed" if evidence["email"]["contains_alertname"] else "failed"
        else:
            evidence["error"] = "SMTP 未在 45s 内收到告警邮件"
        evidence["elapsed_seconds"] = round(time.time() - started, 1)
        evidence["finished_at"] = now_iso()
        out_path.write_text(json.dumps(evidence, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(json.dumps({
            "status": evidence["status"],
            "smtp_received_count": evidence.get("smtp_received_count"),
            "email": evidence.get("email"),
            "error": evidence.get("error"),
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
        smtp.close()
        if container_started:
            run(["docker", "rm", "-f", CONTAINER_NAME], timeout=30)
        shutil.rmtree(temp_dir, ignore_errors=True)


if __name__ == "__main__":
    raise SystemExit(main())
