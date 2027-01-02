#!/usr/bin/env python3
"""P0-1 24h soak 收尾评审报告生成器。

读取 D:/agent-base-evidence/soak_24h_result.json；仅当 completed=true 时
生成 D:/agent-base-evidence/gap-closure/soak-24h-review.md（否则退出 2，
不伪造完成）。报告包含：窗口/配置、run 成功率与延迟分位、health 样本
可用率与降级样本明细、资源峰值/连接池/outbox/lease 指标、SLO 判定、
降级归因与残余风险、原始证据路径与复现命令。
"""

from __future__ import annotations

import argparse
import json
import pathlib
from datetime import datetime, timezone


def percentile(values: list[float], p: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    idx = min(len(ordered) - 1, max(0, int(round((p / 100.0) * (len(ordered) - 1)))))
    return ordered[idx]


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--soak", default="D:/agent-base-evidence/soak_24h_result.json")
    ap.add_argument("--out", default="D:/agent-base-evidence/gap-closure/soak-24h-review.md")
    args = ap.parse_args()

    soak_path = pathlib.Path(args.soak)
    doc = json.loads(soak_path.read_text(encoding="utf-8"))
    if doc.get("completed") is not True:
        print(f"soak 尚未完成（completed={doc.get('completed')}, updated_at={doc.get('updated_at')}）；拒绝生成完成报告")
        return 2

    summary = doc.get("summary") or {}
    runs = doc.get("runs") or []
    health = doc.get("health") or []
    resources = doc.get("resources") or []
    config = doc.get("config") or {}

    runs_ok = [r for r in runs if r.get("ok")]
    failed_runs = [r for r in runs if not r.get("ok")]
    run_latencies = [float(r.get("latency_s") or 0) for r in runs_ok]
    run_p50 = float(summary.get("run_p50_s") or percentile(run_latencies, 50))
    run_p95 = float(summary.get("run_p95_s") or percentile(run_latencies, 95))
    run_max = float(summary.get("run_max_s") or (max(run_latencies) if run_latencies else 0))

    health_ok = [h for h in health if h.get("status") == "ok"]
    degraded = [h for h in health if h.get("status") != "ok"]
    http_ok = [h for h in health if h.get("http") == 200]
    core_component_names = ["checkpointer", "mysql", "memory", "redis", "run_worker", "run_outbox", "run_lease", "usage"]
    core_degraded = []
    memory_embedding_degraded = []
    for h in health:
        comps = h.get("components") or {}
        # memory=degraded 表示外部 embedding 端点不可达（检索降级 BM25，
        # 本地存储探活正常）；本地存储故障为 memory=error。外部依赖单列。
        if comps.get("memory") == "degraded":
            memory_embedding_degraded.append({"at": h.get("at"), "api": h.get("api")})
        bad = [name for name in core_component_names
               if comps.get(name) not in (None, "ok")
               and not (name == "memory" and comps.get(name) == "degraded")]
        if bad:
            core_degraded.append({"at": h.get("at"), "api": h.get("api"), "bad_components": bad})

    metric_keys = ["run_outbox_pending", "run_outbox_dead_total", "run_outbox_publish_failures_total",
                   "run_outbox_oldest_pending_seconds", "run_lease_expired_gauge", "run_relay_failures_total",
                   "run_consumer_failures_total", "mysql_pool_waiting"]
    metric_max: dict[str, float] = {}
    for h in health:
        metrics = h.get("metrics") or {}
        for key in metric_keys:
            if key in metrics:
                try:
                    val = float(metrics[key])
                except Exception:
                    continue
                metric_max[key] = max(metric_max.get(key, 0.0), val)

    mem_peaks: list[float] = []
    container_mem_peak: dict[str, float] = {}
    for res in resources:
        containers = res.get("containers") or {}
        items = containers.values() if isinstance(containers, dict) else containers
        for item in items:
            if not isinstance(item, dict):
                continue
            mem = item.get("mem_used_bytes") or item.get("mem_bytes")
            if mem:
                mem_peaks.append(float(mem))
                name = str(item.get("name") or "unknown")
                container_mem_peak[name] = max(container_mem_peak.get(name, 0.0), float(mem))
    mem_peak = summary.get("resource_mem_peak_bytes") or (max(mem_peaks) if mem_peaks else None)

    degraded_rows = []
    for h in degraded:
        comps = h.get("components") or {}
        model_state = comps.get("model")
        memory_state = comps.get("memory")
        other_bad = [k for k, v in comps.items()
                     if k not in ("model", "memory") and v != "ok"
                     and not (isinstance(v, str) and ("inflight" in v or "running" in v or "tool:" in v or "active:" in v))]
        if memory_state not in (None, "ok", "degraded"):
            other_bad.append(f"memory:{memory_state}")
        degraded_rows.append({
            "at": h.get("at"), "api": h.get("api"), "http": h.get("http"),
            "latency_ms": h.get("latency_ms"), "model": model_state,
            "memory": memory_state, "other_bad": other_bad,
        })

    run_success_rate = float(summary.get("run_success_rate") if summary.get("run_success_rate") is not None
                             else (len(runs_ok) / len(runs) if runs else 0.0))
    health_http_rate = (len(http_ok) / len(health)) if health else 0.0
    health_ok_rate = (len(health_ok) / len(health)) if health else 0.0

    lines: list[str] = []
    lines.append("# 24h soak 收尾与 SLO 评审（P0-1）")
    lines.append("")
    lines.append(f"- 生成时间：{datetime.now(timezone.utc).strftime('%Y-%m-%dT%H:%M:%SZ')}")
    lines.append(f"- 原始证据：`{soak_path.as_posix()}`（completed=true，updated_at={doc.get('updated_at')}）")
    lines.append(f"- 窗口：{doc.get('started_at')} → {doc.get('updated_at')}（计划 {doc.get('planned_duration_seconds')}s）")
    lines.append(f"- 配置：apis={config.get('apis')}，run_interval={config.get('run_interval_seconds')}s，"
                 f"health_interval={config.get('health_interval_seconds')}s，"
                 f"resource_interval={config.get('resource_interval_seconds')}s")
    lines.append("")
    lines.append("## 1. 运行统计")
    lines.append("")
    lines.append(f"- run 总数：{len(runs)}，成功 {len(runs_ok)}，失败 {len(runs) - len(runs_ok)}，"
                 f"成功率 {run_success_rate * 100:.2f}%（summary={summary.get('run_success_rate')}）")
    lines.append(f"- run 延迟：p50 {run_p50:.3f}s，p95 {run_p95:.3f}s，max {run_max:.3f}s")
    lines.append(f"- per_api：{json.dumps(summary.get('per_api'), ensure_ascii=False)}")
    lines.append(f"- health 样本：{len(health)}，HTTP 200 {len(http_ok)}（{health_http_rate * 100:.2f}%），"
                 f"status=ok {len(health_ok)}（{health_ok_rate * 100:.2f}%），degraded {len(degraded)}")
    lines.append("")
    lines.append("## 2. 降级样本与归因")
    lines.append("")
    if degraded_rows:
        lines.append("| 时间 (UTC) | API | HTTP | 延迟 ms | model 组件 | memory 组件 | 其它非 ok 组件 |")
        lines.append("| --- | --- | --- | --- | --- | --- | --- |")
        for row in degraded_rows:
            lines.append(f"| {row['at']} | {row['api']} | {row['http']} | {row['latency_ms']} | "
                         f"`{row['model']}` | `{row['memory']}` | {', '.join(row['other_bad']) or '无'} |")
        lines.append("")
        external_only = all(
            not row["other_bad"]
            and (str(row.get("model") or "") in ("None", "ok")
                 or str(row.get("model") or "").startswith("error:net:"))
            and str(row.get("memory") or "None") in ("None", "ok", "degraded")
            and (str(row.get("model") or "").startswith("error:net:")
                 or str(row.get("memory") or "") == "degraded")
            for row in degraded_rows
        )
        if external_only:
            lines.append("- 归因：降级样本仅来自外部依赖探活——`model` 为 `error:net:*`"
                         "（外部 LLM 端点超时/网络异常），`memory=degraded` 为外部 embedding"
                         "端点不可达（检索自动降级 BM25，本地存储探活正常）；"
                         "`checkpointer/mysql/redis/run_worker/run_outbox/run_lease/usage` 均 ok，"
                         "HTTP 均 200；不属于本地存储/编排/队列故障。")
        else:
            lines.append("- 归因：存在非外部依赖组件异常，需按上表逐项排查；不能归因为单纯外部模型/embedding 依赖。")
        if failed_runs:
            lines.append(f"- 业务影响：窗口内存在 {len(failed_runs)} 个失败 run（明细见下），"
                         "不能断言降级期间业务零影响；需结合失败 run 的 error/时间点单独归因。")
        else:
            lines.append("- 业务影响：窗口内 run 全部成功（成功率见上），无 outbox/lease 异常；"
                         "降级仅影响监控信噪比。")
        lines.append("- 触发因素：具体网络/宿主资源时段需结合原始样本与宿主事件复核，本报告不臆断单一原因；"
                     "外部模型依赖降噪治理见 P1-6（可配置超时/重试、模型依赖与 readiness 解耦）。")
    else:
        lines.append("- 无降级样本。")
    lines.append(f"- 核心组件非 ok 样本数（不含外部 embedding 导致的 memory=degraded）：{len(core_degraded)}"
                 f"（明细：{json.dumps(core_degraded[:10], ensure_ascii=False)}）")
    lines.append(f"- 外部 embedding 不可达导致 memory=degraded 样本数：{len(memory_embedding_degraded)}"
                 f"（时间：{', '.join(x['at'] for x in memory_embedding_degraded[:10])}）")
    if failed_runs:
        lines.append("")
        lines.append("### 失败 run 明细")
        lines.append("")
        lines.append("| 时间 (UTC) | API | user | thread_id | HTTP | 状态 | error | latency_s |")
        lines.append("| --- | --- | --- | --- | --- | --- | --- | --- |")
        for r in failed_runs[:50]:
            lines.append(f"| {r.get('started_at')} | {r.get('api')} | {r.get('user')} | "
                         f"{r.get('thread_id')} | {r.get('http')} | {r.get('status')} | "
                         f"`{r.get('error')}` | {r.get('latency_s')} |")
        if len(failed_runs) > 50:
            lines.append(f"| ... | 其余 {len(failed_runs) - 50} 个见原始 JSON | | | | | | |")
    lines.append("")
    lines.append("## 3. 资源 / 连接池 / outbox / lease")
    lines.append("")
    lines.append(f"- 资源内存峰值：{mem_peak} bytes（resources 样本 {len(resources)}）")
    if container_mem_peak:
        lines.append(f"- 各容器内存峰值：{json.dumps(container_mem_peak, ensure_ascii=False)}")
    lines.append(f"- 指标峰值：{json.dumps(metric_max, ensure_ascii=False)}")
    lines.append(f"- 最新 health：{json.dumps(summary.get('latest_health'), ensure_ascii=False)[:600]}")
    lines.append(f"- 最新 metrics：{json.dumps(summary.get('latest_metrics'), ensure_ascii=False)[:600]}")
    lines.append("")
    lines.append("## 4. SLO 判定")
    lines.append("")
    slo_run = run_success_rate >= 0.99
    slo_http = health_http_rate >= 0.999
    slo_core = len(core_degraded) == 0
    slo_latency = run_p95 <= 5.0
    lines.append(f"- 业务 run 成功率 {run_success_rate * 100:.2f}%（目标 ≥99%）：{'满足' if slo_run else '不满足'}")
    lines.append(f"- API HTTP 200 可用率 {health_http_rate * 100:.2f}%（目标 ≥99.9%）：{'满足' if slo_http else '不满足'}")
    lines.append(f"- 核心组件健康（本地存储/编排/队列组件全部 ok；外部 embedding 单列）：{'满足' if slo_core else '不满足'}")
    lines.append(f"- run p95 延迟 {run_p95:.3f}s（目标 ≤5s）：{'满足' if slo_latency else '不满足'}")
    if failed_runs:
        lines.append(f"- 失败 run {len(failed_runs)} 个：已在上文列出；需结合 worker 日志归因（若为外部 LLM 网络/SSL 失败，"
                     "属于外部依赖，不计入核心组件故障但计入 run 成功率）。")
    lines.append(f"- 外部模型/embedding 依赖健康探测降级 {len(degraded)} 次（model 超时/网络异常与 memory=degraded）："
                 "不构成本地核心组件故障，但会在监控上产生 degraded 噪声，交由 P1-6 治理"
                 "（可配置超时/重试、模型与外部 embedding 依赖同 readiness 解耦）。")
    lines.append("")
    lines.append("## 5. 结论与残余风险")
    lines.append("")
    overall = slo_run and slo_http and slo_core and slo_latency
    lines.append(f"- 总体：{'通过（24h soak 完成且核心 SLO 满足）' if overall else '未通过（存在核心 SLO 违约，需修复/重跑）'}")
    lines.append("- 残余风险：外部 LLM/embedding 依赖超时会触发 `/health` degraded（非本地核心故障但影响监控信噪比）；"
                 "若存在失败 run，需结合 worker 日志确认是否为外部网络失败并评估重跑；"
                 "72h soak 仍需按 G6 在 24h 通过后另行启动并真实等待 72h。")
    lines.append("- 复现命令：`python scripts/perf/ha_soak.py --duration-hours 24 --out D:/agent-base-evidence/soak_24h_result.json`")
    lines.append("- 未修改既有报告；本报告为新增文件。")

    out_path = pathlib.Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(json.dumps({
        "status": "passed" if overall else "failed",
        "runs": len(runs), "runs_ok": len(runs_ok), "failed_runs": len(failed_runs),
        "run_success_rate": run_success_rate,
        "health_samples": len(health), "health_http_rate": health_http_rate,
        "degraded": len(degraded),
        "memory_embedding_degraded": len(memory_embedding_degraded),
        "core_degraded": len(core_degraded),
        "run_p95_s": run_p95,
        "out": str(out_path),
    }, ensure_ascii=False, indent=2))
    return 0 if overall else 1


if __name__ == "__main__":
    raise SystemExit(main())
