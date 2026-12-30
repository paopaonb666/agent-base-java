# ADR-018：Run 实体与持久化执行（0.6.0 主干一期）

- 状态：已采纳（W1–W5 落地，v3 方案 §1–§7）
- 日期：2026-12-30

## 背景

0.5.0 的对话执行以 `ab_thread_states` 快照 + 进程内 `RunLocks`/`RunRegistry`
为中心：没有独立的 run 实体，崩溃后无法接管，SSE 断线无法按 run_id 重连，
配额/取消/审批缺少跨进程 CAS 语义，线程删除与工具副作用之间也缺少墓碑
约束。v3 方案要求把「一次执行」提升为持久化实体 `runs`，把提交、租约、
事件、计量、队列投递都纳入数据库事务与可机检的协议。

## 决策

1. **Run 实体与状态机**：迁移 `0013_run_engine` 建 `runs`（8 状态：`queued`/
   `running`/`paused`/`interrupted`/`succeeded`/`failed`/`cancelled`/`resumed`；
   终态 `succeeded/failed/cancelled/resumed`，`isOccupying` 含
   `queued/running/paused/interrupted`）、`run_events`、`run_steers`、
   `user_run_guards`、`thread_deletions`，并给 `outbox_events` 加
   `available_at/claimed_by/claimed_at`；迁移 `0014_usage_ledger` 建
   `usage_records`（含 `attempt`）；迁移 `0015_run_inputs` 保存 detached run
   输入（`POST /v1/runs` 的 message/attachments/parent_node_id/regenerate）。
   状态迁移封闭校验（`RunStatus.assertTransitionTo`），禁止跳转。
2. **I1 线程独占与用户配额**：`RunService.createRun` 在同一事务内按
   `user_run_guards` 行锁（`INSERT ... ON DUPLICATE KEY UPDATE user_id=user_id`
   + `SELECT ... FOR UPDATE`）→ `thread_index` 行锁 → occupying runs 检查；
   同用户并发创建被行锁串行化（配额 429 `rate_limited`），同线程并发 409
   `run_conflict`/`thread_busy`。`resume` 的 paused 分支新建 `kind=resume`
   run 并受 `uk_runs_resume_of` 唯一约束，源 run 置 `resumed` 写
   `ended_at/outcome`。
3. **提交器与游标**：`CompiledGraph` 经 `RunCommitter`/`TxRunner` 在节点边界
   把 checkpoint、`__run_cursor` 信封（归属只看 `run_id`）、事件批、
   `runs.last_seq` 与租约续期写入同一事务；`RunEventCollector` tee 采集
   （live tap + commit buffer，连续 delta 段合并，顺序保持）；提交 #0 必写；
   `RunCursor` 指向已删除节点时 `cursor_node_removed` 终止，不静默重跑。
   `materializeBranch`/`compactionExtra` 与 Finalizer 清 cursor。
4. **租约、心跳与 fencing**：`claim` CAS 递增 `attempt` 与 `lease_epoch`，
   写 `lease_expires_at`；`HeartbeatLoop` 区分 0 行（立即自弃）与
   SQLException（按本地租约临界判定）；`DbLeaseGuard` 在工具调用前查 DB
   确认租约仍持有，`ToolPool` 透传 `RunLeaseLostException`。诚实边界：栅栏
   把重叠窗缩到「检查通过后、请求发出前」的微秒级；单次外部调用至多重叠
   1 次，副作用工具应使用幂等键；非幂等工具不构成外部分布式事务保证。
5. **Finalizer 与墓碑**：终态后由 `RunFinalizer` 以 `finalizer_claim_token`
   （60s 过期抢占）幂等收尾：树回写、capture 派发、仅成功终态触发
   compaction；`thread_deletions` 墓碑存在时跳过树回写，`RunCommitter` 事务
   前置校验墓碑拒绝迟到提交；线程删除单事务写墓碑 → 取消 occupying run →
   删状态/索引。
6. **队列模式与投递**：`RUN_EXECUTION_MODE=queue` 时 `RunService` 通过
   `RunDispatch.enqueue(txConn, runId, delay)` 递增 `dispatch_seq` 并写
   `outbox_events`（`event_id=md5("run.execute:"+run_id+":"+dispatch_seq)`，
   `INSERT IGNORE`）；`RunOutboxRelay` 两阶段领取（`FOR UPDATE SKIP LOCKED`
   pending→inflight）→ 事务外经独立 RabbitMQ 交换机 `agent-base.runs`
   publisher confirm 发布 → TX2 结算 published / 失败退避（20 次 dead），
   inflight 120s 自愈；`RunQueueConsumer` 手动 ack、不写
   `task_idempotency`、无 TTL 重试/DLQ（消息只是唤醒提示，claim 0 行直接
   ack）。`RunMaintenance` 负责 reaper（过期租约 → interrupted，attempt 未
   耗尽且 `RUN_AUTO_TAKEOVER=true` 重排 queued + 新 `dispatch_seq`，耗尽 →
   failed/max_attempts）、陈旧 queued 重发、interrupted TTL、保留期清理与
   Finalizer 补跑。
7. **SIGTERM drain**：worker 注册 shutdown hook，`RunWorker.drainAndStop`
   先等在途至多 `RUN_DRAIN_TIMEOUT_SECONDS`（默认 25s），超时逐条
   `yieldRun`（attempt-1、回 queued、新 dispatch_seq、lease_epoch 不回退）
   再协作中断本地线程；compose `stop_grace_period: 45s` 必须大于 drain
   超时。`attempt` 在 drain + 新 worker 重新 claim 后净不变。
8. **流式两档与诚实降级**：queue 模式默认 `RUN_LIVE_STREAM=redis-stream`：
   worker 的 live tap 逐条 `XADD run:{id}:live MAXLEN ~4096 EXPIRE 3600`
   （非持久传输、at-most-once、不重放），app 侧 `RunLiveBridge` 从 `0-0`
   `XREAD` 晚订阅可拿早先 token 并转 HTTP SSE，同时 1s 巡检 DB 终态兜底
   关流；`RUN_LIVE_STREAM=off` 或 Redis 不可用/异常时诚实降级为提交视图
   （`RunEventStream` 节点级回放，帧带 `id: seq`）。**queue 模式下
   `invoke` 实时流为节点粒度，逐 token 直播需 Redis Stream 或改回 inline**。
9. **D2 文本修订**：Run 落库两种模式都有；`queue` 模式下 worker 自动接管
   （`RUN_AUTO_TAKEOVER` 仅 queue 模式承诺）；`inline` 模式仅承诺落库/取消/
   暂停恢复/原子计量，**不承诺崩溃接管**（单进程内联执行没有第二个执行者
   是物理事实）。SSE 按 `run_id` 从 `/events` 重连提交视图。
10. **混跑滚动升级（硬性顺序）**：先排空/停掉全部 0.5.0 实例 → 跑迁移
    （单实例 leader `GET_LOCK` 或 app 启动自迁）并校验
    `core_schema_versions` 到 `0015` → 起 0.6.0 app（inline 或 queue）与
    `agent-base-run-worker`（queue）→ 健康检查 `run_worker` 组件 ok。
    回滚反向：先停 worker（drain 让出）→ 降 app → 如需回 0.5.0 只回滚
    代码，数据库新表/新列保留；**禁止 0.5.0 与 0.6.0 同时接流量**（旧进程
    不认识 `__run_cursor`、不写 `runs`，会覆盖新引擎状态）。
11. **at-least-once 与延迟**：队列消息 at-least-once，run 的 claim/fencing
    与幂等提交保证重复投递不重复写终态；`RunDispatch` 的 `available_at`
    支持延迟投递（THREAD_BUSY 退避 `RUN_BUSY_RETRY_SECONDS`）；inline 模式
    无队列投递延迟。`/health` 增 `run_worker`/`run_outbox`/`run_lease`
    组件与 `/metrics` run 指标，`/v1/ops/status` 增 run 观测段。

## 后果

- 0.6.0 默认仍为 inline 单进程形态（行为兼容）；queue 模式需要
  MySQL + RabbitMQ + 独立 worker，Redis Stream 仅用于逐 token 直播且可关闭。
- 线程独占行为变化：同线程 occupying run 未终态时新 invoke 返回 409
  （`run_conflict` / 旧路由 `thread_busy` 映射），旧 `/continue` 非 miner
  409 指引 `/v1/runs/{id}/resume`。
- 迁移 0013–0015 与 `runs` 新表由 `SchemaMigrations` 启动自举（`GET_LOCK`
  串行化、`information_schema` 条件 DDL），与 0.5.0 数据库可共存但不支持
  同时接流量。
- 验收覆盖：真 MySQL 8 集成测试 `MysqlRunStoreIntegrationTest`（11）、
  `MysqlRunExecutorIntegrationTest`（4）、`MysqlRunQueueIntegrationTest`（4）、
  `MysqlRunProtocolIntegrationTest`（3）、`MysqlSchemaIntegrationTest`（4），
  以及 `scripts/e2e/run_e2e.sh` 的 6 段 e2e：两档 live、T3 独立 Python Oracle、
  真 SIGTERM drain（慢 LLM / T20 长工具）与 T1/T15 真进程接管 fencing；
  `run_docker_compose_stop_e2e.sh` 在 CI `docker` job 验证真 compose
  `docker stop`（无 `-t`，45s grace）长工具 drain。
