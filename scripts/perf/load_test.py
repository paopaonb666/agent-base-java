#!/usr/bin/env python3
"""无第三方依赖的 HTTP/SSE 压测脚本。

用法：python scripts/perf/load_test.py --url http://127.0.0.1:8000/health --requests 200 --concurrency 20
"""
from __future__ import annotations

import argparse
import concurrent.futures
import json
import statistics
import time
import urllib.request


def one(url: str, timeout: float) -> tuple[int, float]:
    started = time.perf_counter()
    try:
        with urllib.request.urlopen(url, timeout=timeout) as resp:
            resp.read()
            return resp.status, (time.perf_counter() - started) * 1000
    except Exception:
        return 0, (time.perf_counter() - started) * 1000


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--url", default="http://127.0.0.1:8000/health")
    ap.add_argument("--requests", type=int, default=100)
    ap.add_argument("--concurrency", type=int, default=10)
    ap.add_argument("--timeout", type=float, default=30.0)
    args = ap.parse_args()
    started = time.perf_counter()
    with concurrent.futures.ThreadPoolExecutor(max_workers=args.concurrency) as ex:
        results = list(ex.map(lambda _: one(args.url, args.timeout), range(args.requests)))
    elapsed = time.perf_counter() - started
    lat = sorted(ms for _, ms in results)
    ok = sum(1 for status, _ in results if 200 <= status < 400)
    p95 = lat[int(len(lat) * 0.95) - 1] if lat else 0
    summary = {
        "url": args.url,
        "requests": args.requests,
        "concurrency": args.concurrency,
        "ok": ok,
        "error_rate": round(1 - ok / max(1, args.requests), 4),
        "rps": round(args.requests / elapsed, 2),
        "p50_ms": round(statistics.median(lat), 2) if lat else 0,
        "p95_ms": round(p95, 2),
        "elapsed_s": round(elapsed, 2),
    }
    print(json.dumps(summary, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
