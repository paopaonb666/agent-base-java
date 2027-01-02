#!/usr/bin/env python3
"""容量报告生成器：对目标端点按多档并发跑 load_test.py，输出 Markdown 报告。

用法：
  python scripts/perf/capacity_report.py --url http://127.0.0.1:8000/health \
    --levels 10:100,20:200,50:400 --out capacity-report.md
"""
from __future__ import annotations

import argparse
import json
import pathlib
import subprocess
import sys


def run_level(url: str, concurrency: int, requests: int, timeout: float) -> dict:
    script = pathlib.Path(__file__).with_name("load_test.py")
    proc = subprocess.run(
        [sys.executable, str(script), "--url", url, "--requests", str(requests),
         "--concurrency", str(concurrency), "--timeout", str(timeout)],
        capture_output=True, text=True, check=True,
    )
    return json.loads(proc.stdout)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--url", default="http://127.0.0.1:8000/health")
    ap.add_argument("--levels", default="10:100,20:200,50:400")
    ap.add_argument("--timeout", type=float, default=30.0)
    ap.add_argument("--max-p95-ms", type=float, default=1000.0)
    ap.add_argument("--max-error-rate", type=float, default=0.01)
    ap.add_argument("--out", default="capacity-report.md")
    args = ap.parse_args()

    rows = []
    failed = False
    for spec in args.levels.split(","):
        concurrency, requests = (int(x) for x in spec.split(":"))
        result = run_level(args.url, concurrency, requests, args.timeout)
        ok = result["p95_ms"] <= args.max_p95_ms and result["error_rate"] <= args.max_error_rate
        failed = failed or not ok
        rows.append((concurrency, requests, result, ok))

    lines = [
        "# 容量与负载报告",
        "",
        f"- 目标：{args.url}",
        f"- 阈值：p95 ≤ {args.max_p95_ms} ms，错误率 ≤ {args.max_error_rate:.2%}",
        "",
        "| 并发 | 请求数 | RPS | p50(ms) | p95(ms) | 错误率 | 结果 |",
        "| --- | --- | --- | --- | --- | --- | --- |",
    ]
    for concurrency, requests, r, ok in rows:
        lines.append(
            f"| {concurrency} | {requests} | {r['rps']} | {r['p50_ms']} | {r['p95_ms']} "
            f"| {r['error_rate']:.2%} | {'PASS' if ok else 'FAIL'} |"
        )
    lines += ["", f"结论：{'PASS' if not failed else 'FAIL'}", ""]
    text = "\n".join(lines)
    pathlib.Path(args.out).write_text(text, encoding="utf-8")
    print(text)
    return 0 if not failed else 1


if __name__ == "__main__":
    raise SystemExit(main())
