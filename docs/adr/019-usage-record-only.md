# ADR-019：计量只记不拦（Usage 观测与计量账本，0.6.0 W5）

- 状态：已采纳（W5 落地，v3 方案 §7.4）
- 日期：2026-12-30

## 背景

0.5.0 的 LLM 用量只按 run 汇总到 `runs.prompt_tokens/completion_tokens/
llm_calls`，缺少逐次调用明细：失败候选、fallback、流中断/超时/取消无法
审计，非 run 来源（memory_capture/compaction）的调用无处记账，`/v1/usage`
只能看汇总。v3 §7.4 要求「计量只记不拦」：记录不能改变执行结果，也不能
因为计量写库失败拖垮主流程。

## 决策

1. **逐候选计量**：新增 `core.llm.{LlmCallEnd,LlmCallObserver,LlmCallScope,
   UsageContext,UsageRecorder}`；`LangChain4jRuntime` 对每次 invoke/stream/
   fallback 尝试计时上报 `duration_ms/ok/errorKind`（`stream_stalled`/
   `timeout`/`interrupted`/`error`）；`ResilientModelRuntime` 用 `LlmCallScope`
   传递 `fallbackIndex`（primary=0，第 i 个 fallback=i+1），内层全为
   `LangChain4jRuntime` 时由内层带 token 上报，包装层不重复计费；失败候选
   同样落一条记录（`ok=false` + `errorKind`）。
2. **归属上下文**：`UsageContext` ThreadLocal 绑定当前来源：run 来源
   （`CompiledGraph.executeNode` 绑定 `ledger()::record`，`ToolPool` 线程
   包装透传）写入本次 run 的 `UsageLedger`；`CompactionService.onRunTerminated`
   绑定 `source='compaction'`；`TaskHandlers.memoryCapture` 绑定
   `source='memory_capture'`；其余非 run 来源走 `UsageRecorder` 批刷。
3. **run 来源原子落账**：`RunService.finish` 在状态迁移同一事务内把
   `UsageLedger` 快照写入 `usage_records`（`attempt` 缺省取当前 run.attempt，
   `run_id/user_id/module/thread_id` 缺省补当前 run），并累加
   `runs.prompt_tokens/completion_tokens/llm_calls`（只增不减）；事务失败
   重试可重复读取同一批记录，成功后才由调用方 `clear()`。**不再有
   `flushRun` 之类事务外补写路径**——`runs` 汇总恒等于
   `SUM(usage_records WHERE run_id=? AND source='run')`。
4. **非 run 来源批刷**：`UsageRecorder` 有界队列（`USAGE_QUEUE_CAPACITY`）
   + 单守护线程按 `USAGE_FLUSH_INTERVAL_MS` / `USAGE_BATCH_SIZE` 批量
   `RunStore.insertUsageRecords`；队列满或批失败计入 dropped/failures，
   **绝不让计量异常影响业务线程**；`close()` 最多 drain 5s；`/metrics`
   导出 `usage_recorder_*`；`/health` 增 `usage` 组件：窗口
   `USAGE_WINDOW_SECONDS` 内出现丢弃/失败，或队列非空且成功刷盘超过
   3×interval 判 degraded，窗口滑过自动恢复 ok。
5. **查询与隔离**：`/v1/runs/{id}/usage` 与 `/v1/usage` 在签名身份下仅
   返回当前用户数据（非属主/不存在 404 掩蔽）；`/v1/usage` 提供日桶聚合；
   `USAGE_ENABLED=false` 可关闭非 run 来源批刷（run 来源账本仍随 finish
   原子落库）。
6. **只记不拦**：计量不参与配额/限流/熔断判定，不阻断 LLM 调用；`finish`
   写账本失败随事务回滚（这是正确性要求：run 终态与计量同生共死）；非 run
   批刷失败只降级健康位并重试/丢弃计数。

## 后果

- 每次 LLM 尝试（含失败/回退/取消）在 `usage_records` 可审计，run 汇总与
  明细强一致；非 run 来源计量最终一致（at-least-once 批量，窗口内可能
  延迟 ≤1s）。
- `UsageRecorder` 批失败按条累计 dropped（便于对账），队列满丢弃按条计；
  健康窗口只看窗口内事件，不因历史失败永久 degraded。
- 未做计量数据保留期独立清理（随 `usage_records` 保留策略，当前与 run
  保留期同窗；后续按需增清理任务）。
