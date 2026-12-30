# ADR-007：进程内事件触发器（Java 对等移植）

- 状态：已采纳（W1.5）
- 日期：2026-12-29
- 相关：Python `docs/adr/007-inprocess-scheduler.md`、`docs/reference-differences.md` W1.5 行

## 背景

Python 侧在 0.3.x 落地了进程内事件触发器（ADR-007）与保留期清理任务
（perf B2 / WP2 条目 19）：`SCHEDULER_JOBS_JSON` 声明定时任务，`/v1/triggers/{job_name}`
提供 webhook 手动触发，`/health` 暴露 `scheduler` 组件。Java 侧此前只有
`SCHEDULER_*` / `RETENTION_*` 配置节，没有调度器实现（W1.5 缺口 D5）。

## 决策

1. **新增 `extensions/scheduler`**（零新依赖）：
   - `Scheduler`：每任务独立 daemon 线程循环；调度表达只支持
     `{"every_seconds": N}` 与 `{"daily_at": "HH:MM"}`；连续失败按
     `30s * 2^(n-1)` 指数退避（封顶 1h），成功重置；per-job `ReentrantLock`
     互斥（定时循环与手动触发共用）；`trigger` 经 cached thread pool 异步执行。
   - `SchedulerJob` / `SchedulerError` / `JobRunners`：声明模型与进程内任务
     类型注册表（`noop` / `memory_nightly_capture` / `miner_batch` /
     `thread_retention` / `audit_retention`）。
   - `SchedulerJobs`：内置任务运行器；多实例经 Redis 全局锁去重
     （`lock:nightly_capture` / `lock:miner_batch` / `lock:thread_retention` /
     `lock:audit_retention`），抢不到即让位，持锁期间每 TTL/3 心跳续租。
   - `SchedulerHolder`：Spring bean 持有者；`SCHEDULER_ENABLED=true` 且有任务
     声明时装配并启动，未启用/无声明返回空 holder；声明非法启动快速失败。
2. **HTTP 面**：
   - `POST /v1/triggers/{job_name}`（`TriggersRoutes`）：鉴权先行；job 名
     `^[a-z][a-z0-9_]*$` 且 ≤64（否则 422）；调度器未启用 503；未知名 404；
     成功返回 `{"triggered": job_name, "status": "scheduled"}`。
   - `/health` 新增 `scheduler` 组件（未启用缺席；未运行或连续失败为
     `degraded`，参与整体状态判定）。
3. **保留期清理**：
   - `thread_retention`：两道闸 `RETENTION_ENABLED`（默认 false）与
     `RETENTION_DRY_RUN`（默认 true）；`RETENTION_MAX_IDLE_DAYS` /
     `RETENTION_BATCH_SIZE`；删除前复核活跃度；树锁争用跳过本轮；单条失败
     保留索引行供下轮重试。
   - `audit_retention`：`RETENTION_AUDIT_ENABLED`（默认 false）与
     `RETENTION_AUDIT_DAYS`；工具审计与记忆审计独立失败。
   - `ThreadDataPurger`：线程数据删除唯一收口（树写锁内删除 checkpointer
     含 supervisor 派生键、附件、树节点/指针、计划快照、记忆级联，索引行
     最后删）。
   - 存储能力：`CoreStore.listIdleThreads`、`ToolCallRecorder.deleteOlderThan`、
     `MemoryStore.deleteOldOps` / `deleteOldVersions`、`MemoryService.purgeAudit`。

## 与 Python 的差异

- 调度循环用 daemon 线程 + `Thread.sleep`（Python asyncio task）；`stop()`
  中断并 join 1s，长任务可能不立即退出。
- `ThreadDataPurger` 额外删除 supervisor 派生键 `<thread>@<module>`（对齐
  Java `deleteThread` P2-12；Python `purge_thread_data` 不删派生键）；已接入
  `AgentsRoutes.deleteThread`（W2.4 统一，`purge_memories` 为 Java 侧扩展）。
- `ToolCallRecorder` 仅 memory/mysql（sqlite 后端随 ADR-016 移除），
  `deleteOlderThan` 按 `created_at` 比较且 insert 显式写入 `created_at`。
- `Scheduler.trigger` 经 cached thread pool 而非 Python `spawn_background`
  队列；`Scheduler` 生命周期单次（stop 后不重启，Spring 关闭即停）。
- `ThreadDataPurger` 无 `purge_nodes` 节点摘要级联（Java 无 `node_summaries`
  表，与 W1.3 差异一致）。
