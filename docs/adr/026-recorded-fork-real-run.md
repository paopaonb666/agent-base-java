# ADR-026：recorded fork 生成真实可执行 run

- 状态：已采纳（W23/W19 / P1-7）
- 日期：2027-01-01
- 关系：取代 ADR-024 第 2 条中“recorded fork 仅元数据、不产生真实副作用”的约束

## 决策

1. `ReplayService.forkRecorded` 在注入 `RunService` 时创建真实 queued run：克隆原 run 的输入快照（message/attachments/parent_node/regenerate），线程名由 `RunIds.forkThreadId(module, newRunId)` 生成（取 run id 随机尾段，避免 UUIDv7 时间前缀在同一 ~65s 窗口内撞名），写 `run.create` 与 `replay.fork` 审计事件，可由 worker/executor 正常 claim 执行；inline 模式由 `RunInlineDispatcher` 立即提交执行。
2. 未注入 `RunService` 的旧构造路径保持只读元数据语义（`status=recorded`、`side_effects=replayed-from-record`），兼容既有调用与单测。
3. `POST /v1/runs/{run_id}/fork` 的 `recorded` 与 `live` 两种模式都经 `ownedRunForReplay` 属主校验；live 模式仍允许覆盖 message。
4. 回放/诊断/审计通过 `forked_from`、`parent_run_id` 与 `replay.fork` 审计事件关联原 run。
