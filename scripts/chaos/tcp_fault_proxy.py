#!/usr/bin/env python3
"""真实 TCP 故障代理：stall / reset / half-close / delay，用于 LLM/SSE 故障注入测试。

用法：
  python scripts/chaos/tcp_fault_proxy.py --listen 19090 --target 127.0.0.1:8000 --mode stall --after-bytes 64
"""
from __future__ import annotations

import argparse
import socket
import threading
import time


def relay(src: socket.socket, dst: socket.socket, mode: str, after_bytes: int, delay: float) -> None:
    total = 0
    try:
        while True:
            data = src.recv(4096)
            if not data:
                if mode == "half-close":
                    dst.shutdown(socket.SHUT_WR)
                break
            total += len(data)
            if mode == "reset":
                src.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, b"\x01\x00\x00\x00\x00\x00\x00\x00")
                src.close()
                dst.close()
                return
            if mode == "stall" and total > after_bytes:
                time.sleep(3600)
                return
            if delay > 0:
                time.sleep(delay)
            dst.sendall(data)
    except OSError:
        pass


def handle(client: socket.socket, target: tuple[str, int], mode: str, after_bytes: int, delay: float) -> None:
    try:
        upstream = socket.create_connection(target, timeout=5)
    except OSError:
        client.close()
        return
    t1 = threading.Thread(target=relay, args=(client, upstream, mode, after_bytes, delay), daemon=True)
    t2 = threading.Thread(target=relay, args=(upstream, client, mode, after_bytes, delay), daemon=True)
    t1.start()
    t2.start()
    t1.join()
    t2.join()


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--listen", type=int, default=19090)
    ap.add_argument("--target", default="127.0.0.1:8000")
    ap.add_argument("--mode", choices=["stall", "reset", "half-close", "delay"], default="stall")
    ap.add_argument("--after-bytes", type=int, default=64)
    ap.add_argument("--delay", type=float, default=0.0)
    args = ap.parse_args()
    host, port = args.target.rsplit(":", 1)
    target = (host, int(port))
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", args.listen))
    srv.listen(64)
    print(f"fault proxy {args.mode} 127.0.0.1:{args.listen} -> {target}", flush=True)
    while True:
        c, _ = srv.accept()
        threading.Thread(target=handle, args=(c, target, args.mode, args.after_bytes, args.delay), daemon=True).start()


if __name__ == "__main__":
    main()
