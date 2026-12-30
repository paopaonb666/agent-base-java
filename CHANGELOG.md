# Changelog

本文件格式遵循 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，
版本号遵循 [Semantic Versioning](https://semver.org/lang/zh-CN/)。

## [0.6.0] - 2026-12-30

### Added

- W0 契约门禁先行（0.6.0 主干一期）：新增 `contracts/` 三件套——`openapi.yaml`（44 个既有端点：path/method/参数名/响应码/`x-produces` 流式标注）、`events.schema.json`（8 个封闭 SSE 事件类型的严格 JSON Schema draft 2020-12）、`env.contract.json`（`.env.example` 194 个有效键分节清单）——以及 `contracts/README.md`、`contracts/events.md`。
- 新增 `EnvKeyCatalog` 键清单骨架（`core/config/EnvKeyCatalog.java`，仅键清单与分节，不改 `Settings` 解析；W5 再改为单源驱动）与 `scripts/contracts/gen_env_catalog.py`（生成/`--check` 校验）。
- 新增契约测试：`ContractsOpenApiCoverageTest`（Spring `RequestMappingHandlerMapping` 反射双向覆盖基座路由）、memory 模块 `MemoryContractsOpenApiCoverageTest`（全量 6 控制器含 `/v1/memory*` 13 端点）、`EventsSchemaTest`（8 类型全枚举 + 负向断言）、`EnvContractTest`（`.env.example` ↔ 契约 ↔ catalog 三向相等）。
- 新增 `scripts/contracts/contract_mutation_check.py`（5 连变异：drop-openapi-path / add-unregistered-endpoint / event-type-flip / event-required-drop / env-add-key，每项必须预期红），并接入 CI 新 `contracts` job。
- CI `java` job 增加 MySQL 8.0 / Redis 7 / RabbitMQ 3-management 服务容器与中间件连接 env（供 W1+ 的 `*IT` 使用；W0 现有测试仍不连外部依赖）。
- 根 `pom.xml` 补齐 Maven Central 元数据：`url`、`licenses`（Apache-2.0）、`developers`、`scm`（不发布、不新增发布 workflow）。
- 新增 `docs/freeze-policy.md`（规范源与 Python 冻结口径）、`docs/plans/2026-12-29-mainline-phase1/`（v3 方案存档、基线实测 `baseline.md`、计划索引、`spikes/release-central.md` 发布前置 spike）、`docs/releasing.md`（v0 骨架）。
- W1 Run 存储内核（0.6.0 主干一期）：新增迁移 `0013_run_engine`（`runs` 全列含 v3 `dispatch_seq/busy_retries/queued_at/events_pruned_before_seq/finalizer_claim_token/finalizer_claimed_at`、`run_events`、`run_steers`、`user_run_guards`、`thread_deletions`，以及 `outbox_events` 的 `available_at/claimed_by/claimed_at` 与 `idx_outbox_available`）与 `0014_usage_ledger`（`usage_records` 含 `attempt`）；`SchemaMigrations` 增加 `GET_LOCK('agent_base_schema_migration',30)` 领跑与 `information_schema` 条件 DDL（`EnsureColumn`/`EnsureIndex`，不使用 MySQL 8 不支持的 `ADD COLUMN/CREATE INDEX IF NOT EXISTS`）。
- 新增 `core.run`：`RunStatus` 8 状态机（`isTerminal={succeeded,failed,cancelled,resumed}`、封闭合法迁移表）、`RunStore`/`MysqlRunStore`/`MemoryRunStore`、`RunService`（create/claim/finish/cancel/resume/steer 的 CAS、I1 线程独占、`user_run_guards` 行锁用户配额门、fencing 与 THREAD_BUSY 防御性映射）、`RunDispatch`（`enqueue(txConn, runId, delay)`：`dispatch_seq+1` + `md5("run.execute:"+run_id+":"+dispatch_seq)` `INSERT IGNORE` outbox）、`ThreadDeletionService`（墓碑 + 取消 occupying run + 删状态/索引；`ThreadDataPurger` 已委托）。
- `CoreStore` 新增 `insertOutboxEventIgnore`，`insertOutboxEvent` 统一为 `INSERT IGNORE` 语义（重复 `event_id` 不再抛 1062）；`RunLocks` 标记 `@Deprecated`（新 Run 引擎不再使用，W4 旧路由委托后退役）。
- `Settings` 新增 `RunSettings`（`RUN_MAX_ATTEMPTS=3` / `RUN_LEASE_SECONDS=60` / `RUN_BUSY_MAX_RETRIES=10` / `RUN_BUSY_RETRY_SECONDS=3` / `RUN_MAX_ACTIVE_PER_USER=3`），同步 `.env.example`、`contracts/env.contract.json`、`EnvKeyCatalog`（env 键 194 → 199）。
- 新增 W1 测试：`RunStatusTest` / `RunDomainTest` / `RunServiceMemoryTest` / `RunStoresTest` / `SettingsRunTest` / `SchemaMigrationsTest` 条件 DDL 用例，以及真 MySQL 8 集成测试 `MysqlSchemaIntegrationTest`（迁移全列/索引、条件 DDL 修复、双连接 `GET_LOCK` 并发迁移、`insertOutboxEventIgnore`）与 `MysqlRunStoreIntegrationTest`（CAS 并发、事件序号并发、配额 5 创 3、I1 线程独占、resumed 写 `ended_at/outcome`、`uk_runs_resume_of`、THREAD_BUSY 退避、steer 队列、线程删除单事务）。
- W2 执行内核与提交器（0.6.0 主干一期）：新增 `RunCursor` 信封（`__run_cursor`，归属只看 `run_id`，v=1）、`RunCursorNodeRemovedException`（`cursor_node_removed` 错误码）、`RunEventCollector`（live tap + commit buffer，连续 delta 段合并、step 去重）、`RunCommitter`/`TxRunner`（节点级提交：fencing + checkpoint + cursor + 事件批 + last_seq + 租约续期同事务；`commit0`/`commitNode`/`commitPause`/`commitCancel`/`drainAndCommitSteers`）、`RunExecutionContext`、`LeaseGuard`/`DbLeaseGuard`（工具调用前 DB 校验，查询失败按无法确认中止）、`HeartbeatLoop`（共享 4 线程池；0 行立即自弃 vs SQLException 按本地租约临界分类）、`RunExecutor`（Load 四分支 A 续跑/B 审批恢复/C continue/D 新轮，提交 #0 强制；finish 事务内落账）、`RunFinalizer`（60s claim token 抢占、墓碑跳过树/捕获、仅成功终态 compaction、幂等 `finalized_at`）、`UsageLedger`/`UsageRecord`/`UsageRecordDraft`（上限 500 丢最旧）。
- `RunService.finish` 新增 5 参重载：同一事务写 `usage_records`（含 `attempt` 列）并累加 `runs.prompt_tokens/completion_tokens/llm_calls`、写终态 `error`/`done` 事件；新增 `fail(lease, errorCode, message)` 强制错误码终态。
- `CompiledGraph` 新增 `streamWithTermination(input, config, sink, execCtx)` 新引擎入口（跳过旧 `RunLocks`/`RunRegistry`；cursor 落盘、DB 取消节点边界中止、steer 节点边界注入、审批暂停恢复 `resume_node`）；`MysqlCheckpointer.save(Connection, ...)` 同事务写快照；`TreeService.materializeBranch` 与 `CompactionService.compactionExtra` 清 `__run_cursor`；`CompiledGraph` 压缩钩子改为仅成功终态触发。
- `ToolPool` 在工具执行前经 `LeaseGuard` 校验租约并透传 `RunLeaseLostException`（不归一为错误文本）；`RunStore`/`RunTx`/`MemoryRunStore`/`MysqlRunStore` 新增 `heartbeat`、`isLeaseHeld`、`insertUsageRecords`、`listUsageByRun`、`listUsageByUser`。
- `Settings.RunSettings` 新增 `RUN_HEARTBEAT_SECONDS=15`（校验 ≥1），同步 `.env.example`、`contracts/env.contract.json`、`EnvKeyCatalog`（env 键 199 → 200）。
- 新增 W2 测试：`RunCursorTest` / `RunEventCollectorTest` / `HeartbeatLoopTest` / `LeaseGuardTest` / `RunExecutorTest` / `RunFinalizerTest` / `CursorBypassTest`，以及真 MySQL 8 集成测试 `MysqlRunExecutorIntegrationTest`（T0 多轮与审批恢复游标落库、T1/T15 接管与僵尸 worker fencing、T18 finish 原子计量与 Finalizer 跨实例幂等、T19 心跳抖动与 0 行易主分类）。
- W3 队列、投递与维护（0.6.0 主干一期）：新增 `RunOutboxRelay`（两阶段 pending→inflight→published；发布失败 attempts+1 按 `available_at` 退避、20 次置 dead；inflight 120s 自愈回 pending；网络发布不持行锁）、`RunMaintenance`（reaper 限流批 `RUN_REAPER_BATCH`：过期租约 → interrupted，`RUN_AUTO_TAKEOVER` 决定重排 queued + 新 `dispatch_seq` 或保留待人 resume，attempt 耗尽 failed/max_attempts；陈旧 queued 按 `queued_at` 重发；interrupted TTL → failed/interrupted_expired；保留期 30/30 清理终态 run + run_events/run_steers，遵守 `RETENTION_ENABLED`/`DRY_RUN`；Finalizer 补跑）、`RunRelayRunner`、`RunHealth`（`run_worker`/`run_outbox`/`run_lease` 健康与 metrics）。
- 新增 `extensions.runqueue`：`RunQueuePublisher`（独立交换机 `agent-base.runs` + 队列 `RUN_QUEUE_NAME`，持久化消息 + publisher confirm 5s，`message_id=event_id`）、`RunQueueConsumer`（自有 AMQP channel、`basicQos=RUN_WORKER_CONCURRENCY`、手动 ack；不写 `task_idempotency`、不设 TTL 重试队列/DLQ 丢弃）。
- 新增 `entrypoints.worker`：`RunWorker`（claim 0 行直接 ack 忽略；drain 先等在途，超时逐条优雅让出 `attempt-1` + 新 `dispatch_seq` 入队并协作中断本地线程）、`RunWorkerRuntime`（consumer + relay + maintenance 三合一生命周期）、`RunWorkerMain`（独立 `agent-base-run-worker` 主类，SIGTERM shutdown hook drain，`RUN_DRAIN_TIMEOUT_SECONDS=25`）。
- `RunService` 新增 `yieldRun`（drain 优雅让出）、`reapExpiredLease`、`expireInterrupted`、`resendStaleQueued`；`RunStore`/`MemoryRunStore`/`MysqlRunStore` 新增 outbox 两阶段领取/结算/统计、过期租约/陈旧 queued/interrupted 候选、保留期清理、Finalizer 补跑候选与运行态观测；`RunCommitter` 提交前校验线程删除墓碑。
- `RunSettings` 新增 W3 配置：`RUN_EXECUTION_MODE=inline`、`RUN_AUTO_TAKEOVER=true`、`RUN_QUEUE_URL=`（queue 模式必填 fail-fast）、`RUN_QUEUE_NAME=agent-base.runs.execute`、`RUN_REAPER_INTERVAL_SECONDS=15`、`RUN_WORKER_CONCURRENCY=2`、`RUN_WORKER_MAINTENANCE_ENABLED=true`、`RUN_WORKER_RELAY_ENABLED=true`、`RUN_OUTBOX_RELAY_ENABLED=true`、`RUN_DRAIN_TIMEOUT_SECONDS=25`、`RUN_QUEUE_STALE_SECONDS=60`、`RUN_REAPER_BATCH=50`、`RUN_RETENTION_DAYS=30`、`RUN_EVENTS_RETENTION_DAYS=30`、`RUN_INTERRUPTED_TTL_SECONDS=86400`，同步 `.env.example`、`contracts/env.contract.json`、`EnvKeyCatalog`（env 键 200 → 215）。
- `ServerConfiguration` 在 queue 模式且 `RUN_OUTBOX_RELAY_ENABLED=true` 时启动 app 侧兜底 outbox relay；`docker-compose.yml` 新增 `run-worker` 服务（profile `run-worker`，`stop_grace_period: 45s`）并为 app 增加 `stop_grace_period: 20s`；`/health` 增 `run_worker`/`run_outbox`/`run_lease` 组件，`/metrics` 增 outbox/lease/relay/maintenance/consumer/drain 指标，`/v1/ops/status` 增 `run` 观测段。
- 新增 W3 测试：`RunOutboxRelayTest` / `RunMaintenanceTest` / `RunWorkerTest` / `RunQueueConsumerTest` / `RunQueuePublisherTest` / `RunHealthTest` 与 `SettingsRunTest` W3 用例，以及真 MySQL 8 集成测试 `MysqlRunQueueIntegrationTest`（T2/T17/T20/T21 与 reaper/保留期/Finalizer 补跑）。
- W4 协议面与 live 桥（0.6.0 主干一期）：新增 `entrypoints.server.routes.RunsRoutes`（`POST /v1/runs` 创建/`GET /v1/runs` 键集游标列表/`GET /v1/runs/{id}` 详情/`GET /v1/runs/{id}/events` 提交视图 SSE/`POST /v1/runs/{id}/cancel|steer|resume|retry`/`GET /v1/runs/{id}/usage`/`GET /v1/usage` 日桶聚合；非属主/不存在 404 掩蔽，错误码仅增 `run_conflict`）。
- 新增 `entrypoints.server.RunEventStream`（分页回放 `(after_seq, high]` 带 `id: seq`、`RUN_SSE_IDLE_PROBE_MS` 静默巡检补发、终态且 `lastSent>=last_seq` 关流、缺失终态事件合成 `done`/`error`、ping 无 id、每用户 `RUN_SSE_MAX_PER_USER` 订阅配额）与 `RunLiveBridge`（queue 模式 `run:{id}:live` Redis Stream `XADD MAXLEN~4096 EXPIRE 3600` / `XREAD 0-0`，`RUN_LIVE_STREAM=off` 或 Redis 不可用/异常降级提交视图，1s DB 终态兜底）；`LettuceRedisService`/`RedisService` 新增 `xadd`/`xread` 与 `StreamEntry`。
- 新增 `entrypoints.server.RunInlineDispatcher`（inline 模式 app 进程内异步 claim/执行 `/v1/runs` 创建的 run；queue 模式 no-op）；`RunWorkerMain` 输入源改为读取 `run_inputs` 重建 `GraphState`。
- 新增 `RunInput` 与迁移 `0015_run_inputs`（`run_inputs` 表：与 runs 同事务保存 `message/attachments_json/parent_node_id/regenerate`，供 inline/worker 首轮 apply input）；`RunService.createRun(NewRunRequest, RunInput)` 重载；`RunStore`/`RunTx`/`MemoryRunStore`/`MysqlRunStore` 新增 `insertRunInput`/`findRunInput`。
- `RunCommitter`/`RunService.finish`/`fail` 在提交事务内按 `RUN_EVENTS_PRUNE_KEEP` 裁剪最旧事件并推进 `runs.events_pruned_before_seq`；`RunEventStream`/`RunsRoutes` 对 `after_seq < 水位` 返回 `410 events_expired`（`GlobalExceptionHandler` 输出 `{"detail","code":"events_expired","pruned_before_seq"}`）；`RunService.finish`/`fail` 的 `done`/`error` 载荷补 `run_id`。
- `Events` 新增 `RunEvent(run_id, attempt, started_at)`（`type=run`，登记 `typeOf`）与 `DoneEvent`/`ErrorEvent` 可选 `run_id`；`ErrorCode` 新增 `run_conflict`；`contracts/events.schema.json` 同步（9 类型）；`contracts/openapi.yaml` 新增 `/v1/runs*`、`/v1/usage` 10 个 operation 与核心资源严格 schema（`components.schemas`：Run/RunList/RunEvent/Usage/UsageDaily/UsageList 等）；`OpenApiStrictLintTest` 递归 lint；契约变异脚本扩为 6 连（新增 `openapi-core-schema-unstrict`）。
- `RunStore`/`MemoryRunStore`/`MysqlRunStore` 新增 `listRunsByUser`（`(created_at, run_id)` 降序键集分页，thread/status 过滤）；`RunsRoutes` 游标为 URL-safe base64(runId)。
- 旧路由映射：`AgentsRoutes` 四处 `RunRegistry.LastRun` 改为查 `runs` 表（无 runs 行回落进程内记录；`succeeded/resumed` 对齐 `done`）；旧 `/threads/{tid}/steer` 优先委托当前 occupying run 的 `RunService.steer`；`/continue` 对非终态线程 409 指引 resume、非 miner 模块 409 `run_conflict`（不再空转 200）。
- `Settings.RunSettings` 新增 W4 配置：`RUN_LIVE_STREAM=redis-stream`、`RUN_SSE_IDLE_PROBE_MS=2000`、`RUN_SSE_MAX_PER_USER=3`、`RUN_SSE_REPLAY_BATCH=200`、`RUN_EVENTS_PRUNE_KEEP=2000`（含校验）；`RateLimitSettings`/`IdempotencySettings` 默认保护前缀新增 `/v1/runs`、`/v1/usage`；同步 `.env.example`、`contracts/env.contract.json`、`EnvKeyCatalog`（env 键 215 → 220）。
- 新增 W4 测试：`RunsRoutesTest` 11、`RunEventStreamTest` 8、`RunLiveBridgeTest` 5、`RunInlineDispatcherTest` 2、`RunCommitterPruneTest` 1、`SettingsRunTest` W4 用例，以及真 MySQL 8 集成测试 `MysqlRunProtocolIntegrationTest` 3（run_inputs 往返、listRunsByUser 键集分页、prune 水位）。

- W5 计量与配置单源（0.6.0 主干一期）：新增 `core.llm.{LlmCallEnd,LlmCallObserver,LlmCallScope,UsageContext,UsageRecorder}`；`LangChain4jRuntime` 对每次 invoke/stream/fallback 尝试计时上报 `duration_ms/ok/errorKind`（stream_stalled/timeout/interrupted/error），`ResilientModelRuntime` 通过 `LlmCallScope` 传 `fallbackIndex`（primary=0，第 i 个 fallback=i+1）且避免内层/包装层双计；`UsageContext` 绑定 run 来源（`ledger()::record`）与非 run 来源（`memory_capture`/`compaction`/`internal`），`UsageRecorder` 有界队列 + 单守护线程按 1s/批量刷盘 + 失败/丢弃窗口健康（窗口滑过自愈）+ `/metrics` 导出 + close drain ≤5s。
- `RunStore`/`MemoryRunStore`/`MysqlRunStore` 新增 `insertUsageRecords(List<UsageRecordDraft>)` 批写；`AgentRuntime` 提前构建 `RunStore`/`UsageRecorder` 并把 observer 透传给主/fallback/fast/memory pipeline LLM，`close()` 先 drain `UsageRecorder` 再关组件最后 `MySqlPools.closeAll()`；`CompiledGraph.executeNode` 绑定 run 来源 `UsageContext`、`ToolPool` 线程包装透传上下文；`CompactionService.onRunTerminated` 绑定 `source='compaction'`；`TaskHandlers.memoryCapture` 绑定 `source='memory_capture'` 并新增 `dispatchCapture(runtime, run)`（taskQueue 支持时 publish + `idempotency_key=capture:{runId}`，否则本地执行），`RunInlineDispatcher`/`RunWorkerMain` 的 `RunFinalizer` 注入该派发。
- `MySqlPools` 增加 `socketTimeout=15000` 与 `closeAll()`（避免半开连接无限阻塞、保证关池顺序）；`SystemRoutes` `/health` 增 `usage` 组件（窗口内丢弃/失败或刷盘停滞为 degraded，窗口滑过自愈），`/metrics` 追加 `usage_recorder_*` 指标。
- `Settings.UsageSettings` 新增 `USAGE_ENABLED=true`、`USAGE_FLUSH_INTERVAL_MS=1000`、`USAGE_BATCH_SIZE=200`、`USAGE_QUEUE_CAPACITY=4096`、`USAGE_WINDOW_SECONDS=60`（含校验）；`.env.example` 增 5 键（225 键）。`EnvKeyCatalog` 扩展为 `(key, section, sampleValue, consumedBySettings)` 并由 `scripts/contracts/gen_env_catalog.py` 同步生成 `contracts/env.contract.json`（含 `sampleValue`/`consumedBySettings`）；新增 `EnvKeyCatalogParameterizedTest` 逐键以 `sampleValue` 调 `Settings.load` 断言快照变化（单值枚举键断言非法值被点名拒绝，Python 专属 `SEARCH_DDGS_BACKEND` 断言显式忽略）。
- 配置补齐：`Settings.ToolkitSettings` 新增并解析 `TOOL_RETRY_*`、`TOOL_BLACKLIST_*`、`TOOL_GLOBAL_FAILURE_*`、`TOOL_ARG_REPAIR_MAX_ATTEMPTS`、`TOOL_ROUTING_*`、`TOOL_FEWSHOT_*`（此前 `.env.example` 有文档但 Java 静默忽略）；`liftLegacyFlatFields` 增加 `tool_` 前缀；`ObservabilitySettings` 新增 `langsmithTracing/langsmithApiKey` 并接入 `Observability.logTracingConfig(Settings)`（`.env.example` 的 `LANGSMITH_TRACING` 默认改为 `false` 与 Java 实际默认一致）。
- 新增 W5 测试：`LlmCallObserverTest` 5、`UsageRecorderTest` 5、`TaskHandlersCaptureTest` 3、`CompactionUsageSourceTest` 1、`SettingsUsageTest` 2、`EnvKeyCatalogParameterizedTest` 2、`RunsRoutesTest` +1 签名身份用量隔离、`MySqlPoolsConfigTest` +socketTimeout/closeAll 断言（合计 19 个新用例）。
- 验收补齐（W0–W6 验收报告 R 缺口，第四轮）：新增 `scripts/e2e/mock_mcp_http.py`（零依赖 MCP streamable_http 慢工具 + 会话取消 abort 计数）与 `run_docker_compose_stop_e2e.sh`（CI `docker` job 真 compose `docker stop` 无 `-t` 按 `stop_grace_period: 45s` 验证长工具 drain、`RUN_DRAIN_TIMEOUT_SECONDS=2` 让出 queued attempt 净减 1、重启同服务 worker 续跑 succeeded、工具计数 starts=2/ends=1/abort=1）；`mock_llm_stdlib.py` 支持 `E2E_MOCK_BIND` 供容器访问宿主 mock。
- 验收补齐（W0–W6 验收报告 R 缺口，第三轮）：新增 `scripts/e2e/mock_mcp_slow.py`（零依赖 MCP stdio 慢工具 + start/end 计数）与 `mock_llm_stdlib.py` 的 `tool/toolfast/slowtool` 工具调用模式（多段 delta + tool_call 交错）；新增 `run_t3_oracle_e2e.py`（Python 独立抓流器：off 双实例断线重连 + `after_seq` 优先于 `Last-Event-ID` + live 归一 + 直读 MySQL `run_events` Oracle）、`run_long_tool_drain_e2e.py`（T20 真长工具 SIGTERM drain：工具协作中止 starts=2/ends=1、worker2 从 cursor.next 续跑、attempt 净不变）；`run_fencing_e2e.py` T15 改为工具调用前冻结并断言外部工具计数仅 B 的 1 次 start/end；`run_e2e.sh` 扩为 6 段并新增第三个 off app 实例，CI `e2e` job 安装 `pymysql`；README/ADR-018/deployment/差异登记同步。
- 验收补齐（W0–W6 验收报告 R 缺口，第二轮）：`RunEventStreamTest` 增独立 Oracle 断线重连用例（30 次中途断线交替两个 `RunEventStream` 实例，多段 delta 与 tool_call 交错，逐帧校验无缺号/重号、done 恰一次且与直读 `run_events` 行完全一致）；`LlmCallObserverTest` 增半开流 `stream_stalled` 与取消 `interrupted` 的 `duration_ms/ok/errorKind` 断言；`SystemRoutesHealthTest` 增 `/health` `usage` 组件窗口降级→自愈→关闭缺席矩阵；真 MySQL 集成测试补 T17 领取 `claimed_by/claimed_at`、inflight 互斥与 THREAD_BUSY 重投投递，T18 finish COMMIT 后（Finalizer 前）汇总与明细即相等，T21 重启后墓碑持久且迟到提交仍被拒、Finalizer 跨实例跳过树尾/捕获；新增 `scripts/e2e/run_fencing_e2e.py` 并在 `run_e2e.sh` 第 4 段执行真进程 T1 `kill -9` 接管与 T15 `SIGSTOP` 僵尸 + `SIGCONT` 零迟到写入。
- W6 版本、发布与文档收口（0.6.0 主干一期）：版本单源根 `pom.xml` `<revision>0.6.0</revision>` + 子模块 `${revision}`；新增 `agent-base/src/main/resources/version.properties`（`version=${revision}`，模块单独 filtering）与 `Version.java`（读 classpath，缺失/为空/含 `${` 或 `@` 占位符/非法 semver 直接抛错，`main` 打印版本）；`VersionTest` 2 与 failsafe `VersionInfoIT` 1（以 `Version.VERSION` 为期望：JAR manifest `Implementation-Version`、jar 内 `version.properties` 无占位符、`java -cp jar Version == Version.VERSION`）；`maven-jar-plugin` manifestEntries 与 flatten-maven-plugin 1.7.0（`resolveCiFriendliesOnly`，`.flattened-pom.xml` 已 gitignore）。
- 新增 `release` profile：`maven-source-plugin` 3.3.1、`maven-javadoc-plugin` 3.11.2（doclint none）、`maven-gpg-plugin` 3.2.7（默认 `gpg.skip=true`，tag 发布显式 `-Dgpg.skip=false`，口令取 `GPG_PASSPHRASE`）、`central-publishing-maven-plugin` 0.12.0（`autoPublish=true`、`waitUntil=validated`）；`cyclonedx-maven-plugin` 2.9.1 在 package 阶段生成两模块 `target/bom.json`（compile/runtime scope，不含 test/provided/system，skipNotDeployed）；`pitest-maven` 1.17.4 + `pitest-junit5-plugin` 1.2.1 在 verify 阶段对 `core.run.*` 变异测试（`mutationThreshold=60`，`-Dpit.skip=true` 可跳过；PIT 不解析 surefire `@{argLine}`，避免 JaCoCo 开启时重复挂 agent / 关闭时字面量报错）；JaCoCo 全局 LINE 门 0.80 + 新类显式 includes（`core/run/**`、`RunWorkerMain`、`RunsRoutes`、`RunEventStream`、`RunLiveBridge`、`extensions/runqueue/**`、`EnvKeyCatalog`）LINE ≥0.85 / BRANCH ≥0.75。
- 新增 `scripts/release/staging_gate.sh`（`REV` 缺省读 pom `<revision>`；`mvn -Prelease -DskipTests install` 到临时本地仓库 → 校验 6 个 jar（主/sources/javadoc × 两模块）→ 两模块 installed POM 无 `${` 残留、父 POM 无 `${project.version}`/`${revision}` 残留 → 空目录消费者 POM 仅指向 file:// stage 仓库 `dependency:resolve` → `java -cp agent-base-<REV>.jar Version == REV`；支持 `MVN_BIN`/`JAVA_BIN`/`PYTHON_BIN`/`STAGE_REPO_DIR`/`CONSUMER_REPO_DIR`）与 `scripts/release/osv_gate.py`（osv-scanner v2 `scan --sbom` 调用、v1 回退；CVSS3 base 计算 + `database_specific.severity`；仅 HIGH/CRITICAL 退出 1，LOW/MEDIUM/UNKNOWN 打印不阻断）。
- 新增 `.github/workflows/release.yml`（tag `v*`：verify 剥 `v` 校验 `REV == pom <revision>` 并跑 staging gate → publish 导入 GPG + `mvn -Prelease -Drevision=$REV -Dgpg.skip=false deploy` → confirm 匿名消费者重试解析 Central 制品）；`ci.yml` 新增 `release-dry-run`（staging gate）、`sbom-osv`（package 生成 SBOM + go install osv-scanner + `osv_gate.py`）、`e2e`（MySQL 8/Redis 7/RabbitMQ 3 服务容器 + `scripts/e2e/run_e2e.sh`），`java` job timeout 30 且 env 增 `REQUIRE_MYSQL_IT=true`，`contracts` job 测试列表增 `OpenApiStrictLintTest,EnvKeyCatalogParameterizedTest`，`docker` job 读取 pom revision 传 `--build-arg REVISION` 并校验镜像 `org.opencontainers.image.version` label。
- Dockerfile 增加 `ARG REVISION=0.6.0`、`mvn -Drevision=${REVISION}`、版本 label、通配 COPY `agent-base-*-exec.jar` / `agent-base-memory-*-exec.jar` 为固定 `/app/agent-base-exec.jar` 与 `/app/agent-base-memory-exec.jar`（ENTRYPOINT 后者）。
- e2e 脚本整理入 `scripts/e2e/`（`git mv` `mock_llm.py`/`e2e_mock_server.py`/`tree_check.py`）：新增零依赖 stdlib OpenAI mock `mock_llm_stdlib.py`（模型名含 slow 时 sleep `E2E_SLOW_SECONDS` 默认 10s）、`run_protocol_e2e.py`（POST /v1/runs → SSE /events → 终态/usage/跨用户 404，`--tier live|off|inline`）、`run_queue_sigterm_e2e.py`（真 SIGTERM drain：慢 LLM 在途让出 queued attempt-1 → 新 worker 续跑 succeeded attempt 回原值）、`run_e2e.sh`（mock stdlib + 消息树 memory + queue live/off 两 app + worker + SIGTERM 段；支持 `E2E_SKIP_TREE=1`/`E2E_SKIP_QUEUE=1`）。
- 生产接线：`RunWorker.handleRun` 与 `RunInlineDispatcher.execute` 构造 `RunLiveBridge` 并把 `liveTap(runId)` 传给 `executor.execute`，执行后 `tapTerminal` 向 live tap 补发 error/done（补齐 queue live 逐 token 与 inline live 帧）；`RunWorkerMain` 抽出 `runWithSettings`/`buildWorkerRuntime` 可测 seam。
- 新增 W6 测试：`VersionTest` 2、`VersionInfoIT` 1（failsafe）、`RunStoreDefaultsTest` 2、`UsageLedgerTest` 1、`RunRelayRunnerTest` 2、`MemoryRunStoreBranchesTest` 6、`RunServiceBranchesTest` 7、`RunQueueEdgeTest` 6、`RunLiveBridgeTest` 扩至 9、`RunEventStreamTest` 扩至 12、`RunWorkerMainTest` 扩至 6、`RedisServiceIntegrationTest` 扩至 8（新增真 Redis stream `XADD`/`XREAD 0-0` 回放用例；surefire 合计 +40；另修复 `MemoryRunStoreBranchesTest` 同毫秒 createdAt 依赖随机 runId 排序的抖动）。
- 文档：新增 `docs/adr/018-run-entity-and-durable-execution.md`（Run 实体/持久化/队列/drain/流式降级/D2 修订/0.5→0.6 混跑升级）与 `docs/adr/019-usage-record-only.md`（计量只记不拦）；重写 `README.md`（`<!-- version:0.6.0 -->`、模块/构建/运行/inline+queue/端点/配置/质量门/差异表/scripts/e2e/文档索引）与 `docs/releasing.md`（版本单源、可执行验证命令、staging gate 步骤、tag/Central 发布、部署顺序/回滚、流式降级与 D2、发布后确认）；`docs/deployment.md` 版本/脚本路径更新并新增 §9 0.6.0 部署补充；`docs/reference-differences.md` 追加 0.6.0 W1–W6 差异行并更新脚本路径。

### Changed

- 差异登记簿改名：`git mv` 迁移为 `docs/reference-differences.md`（保留历史）；全仓引用同步更新；文件头补三行性质说明，§二改称「规范面（原 Java 侧扩展）」，§三「待修」保留（清零目标 W6）。
- `README.md` 顶部增加规范源声明（本仓库为 canonical implementation；Python 仓冻结为对照实现）；`CONTRIBUTING.md` 契约源口径更新为本仓库 `contracts/`（同 PR 更新并过 `contracts` job）。
- 仅测试范围新增依赖：`com.networknt:json-schema-validator:1.5.6`、`org.yaml:snakeyaml`（版本随 Spring Boot BOM）；无生产运行期新依赖、无表/迁移/路由/事件类型改动、`Settings` 解析逻辑未改。
- W1：`CoreStore.insertOutboxEvent` 改为 `INSERT IGNORE`（幂等）；`MysqlCoreStore` 自举入口抽出 `MysqlSchema.ensure` 与 `MysqlMigrationExecutor` 供 RunStore 共用；`AgentRuntime` 增加 `runStore()`（随 checkpointer 后端装配 memory/mysql，未知后端为 null）。
- W2：`CompiledGraph` 压缩钩子由「失败/取消也触发」改为仅 `DONE`/`PARTIAL` 成功终态触发（v3 §2.3）；`RunService.finish` 终态写 `done`/`error` 事件并累加汇总（旧 3/4 参重载保留委托）；`ToolPool` 工具执行前增加租约栅栏。
- W4：旧 `/continue` 非 miner 由「200 done-only 空转」改为 409（`run_conflict`，指引新对话或 `/v1/runs/{id}/resume`），非终态线程 409 指引 resume（行为变化）；`MysqlRunStore.lockUserGuard` 由 `INSERT IGNORE` 改为 `INSERT ... ON DUPLICATE KEY UPDATE user_id=user_id`（并发建 run 时直接取排他锁，消除共享锁升级死锁；同步 `feat/mainline-w3` 修复 CI 偶发失败）。
- W5：`AgentRuntime.close()` 关停顺序改为先 drain `UsageRecorder`（≤5s）再关其余组件、最后关闭 MySQL 共享池；`/health` 增 `usage` 组件、`/metrics` 增 usage recorder 指标；`Settings` 解析 `TOOL_*` 韧性/路由/few-shot 与 `LANGSMITH_*` 键（此前被静默忽略）；`.env.example` 的 `LANGSMITH_TRACING` 默认 `true` → `false`（与 Java 默认关闭追踪一致）。
- W6：`RunWorker`/`RunInlineDispatcher` 执行 run 时向 `RunLiveBridge` 发 live 帧并在结束补 error/done；`RunWorkerMain` 支持注入 runtime factory 测试；`scripts/e2e/*` 旧脚本路径迁移（文档与脚本引用同步）；Dockerfile 通配 COPY exec jar 并带版本 label；CI `java` job 增 MySQL IT 强制与超时 30 分钟。
- W6 修复：`RunWorkerRuntime.shutdown` 停机时先 `RunQueueConsumer.stopConsuming()`（basicCancel、不关在途 executor）再 drain，避免旧 worker 在 yield 后仍消费并 ack 重排消息导致 run 永久 queued（T20 长工具 drain 实测竞态）；`McpClient.request` 对线程已中断的写失败不再触发重连重试，避免取消/让出长工具时二次调用外部工具。
- W6 修复：`docker-compose.yml` 的 `worker`（TaskWorkerMain）与 `run-worker`（RunWorkerMain）此前用 `command` 覆盖，但镜像 ENTRYPOINT 固定为 `java -jar /app/agent-base-memory-exec.jar`，command 仅被追加为 jar 参数、容器实际仍起成 app 服务；改为 `entrypoint` 覆盖，确保 compose 中两个 worker 真正运行对应主类（由 `run_docker_compose_stop_e2e.sh` 实跑验证）。
- W6 修复：`LettuceRedisService.xadd` 参数顺序修正为 `sync.xadd(key, args, fields)`（原调用误落变参重载导致 Netty `EncoderException`、live tap 静默失败只剩 `done` 兜底）；`MySqlPools` 新增 `ShutdownGate`/`expectGracefulShutdown()`，JVM `mysql-pools-close` hook 等待 worker/Spring 优雅停机门关闭（上限 40s）后再关池，`RunWorkerMain` 与 `ServerConfiguration` 登记并释放门，避免 SIGTERM drain 让出时池已关闭导致 `IllegalStateException`。
- W6 依赖升级（清除 OSV 基线 HIGH/CRITICAL 阻断）：`spring-boot.version` 3.3.13 → **4.2.1**（Spring Framework 7.1.1、Tomcat 11.0.30、Netty 4.2.22.Final、Lettuce 7.8.0.RELEASE、amqp-client 5.37.1、Jackson 3.1.9；Jackson 2 由 langchain4j BOM 管理为 2.21.9）；显式管理 `opennlp-tools` 2.5.14（原传递 2.5.4）与 `protobuf-java` 3.25.9（原传递 3.25.1）；`junit-bom` 前置保持 JUnit 5.10.5（与 PIT 1.17.4/1.2.1 兼容）。适配 Spring 7/Lettuce 7：`RedisServices` 改用 `RedisURI.setAuthentication(char[])` 与 `RedisURI.setTimeout(Duration)`；`GlobalExceptionHandlerTest` 对齐 `HttpMessageNotReadableException(String,HttpInputMessage)`、`NoResourceFoundException(HttpMethod,String,String)` 与 `HttpStatus.CONTENT_TOO_LARGE`。两模块 SBOM 83/84 组件，OSV 预查 0 漏洞（原 53 条 HIGH/CRITICAL 阻断清零）。

### Docs

- 0.6.0 主干一期 W0 基线实测：`mvn -B verify` 1336 tests（1090 + 246）、0 skipped、JaCoCo 行覆盖 0.8354 / 0.8222；44 端点 / 194 env 键 / 8 SSE 事件 / 迁移 0011–0012（详见 `docs/plans/2026-12-29-mainline-phase1/baseline.md`）。
- W1 后实测：`mvn -B verify` 1393 tests（1146 + 247）、0 skipped、JaCoCo 行覆盖 0.8470 / 0.8227；199 env 键 / 迁移 0011–0014；真 MySQL 8 集成测试 15 用例通过（详见 `baseline.md` 的「W1 后」节）。
- W2 后实测：`mvn -B verify` 1423 tests（1176 + 247）、0 skipped、JaCoCo 行覆盖 0.8447 / 0.8227（`core.run` 0.8842 / 0.7350）；200 env 键；真 MySQL 8 集成测试 19 用例通过（详见 `baseline.md` 的「W2 后」节）。
- W3 后实测：`mvn -B verify` 1447 tests（1200 + 247）、0 skipped、JaCoCo 行覆盖 0.8338 / 0.8227（`core.run` 0.8477 / 0.6934）；215 env 键；真 MySQL 8 集成测试 23 用例通过（详见 `baseline.md` 的「W3 后」节）。
- W4 后实测：`mvn -B verify` 1480 tests（1233 + 247）、0 skipped、JaCoCo 行覆盖 0.8319 / 0.8227（BRANCH 0.7203；`core.run` 0.8471 / 0.6975）；220 env 键 / 9 SSE 事件 / 迁移 0011–0015；真 MySQL 8 集成测试 26 用例通过（详见 `baseline.md` 的「W4 后」节）。
- W5 后实测：`mvn -B verify` 1499 tests（1252 + 247）、0 skipped、JaCoCo 行覆盖 0.8349 / 0.8227（BRANCH 0.7239；`core.run` 0.8451 / 0.6920）；225 env 键 / 9 SSE 事件 / 迁移 0011–0015；真 MySQL 8 集成测试 26 用例通过（详见 `baseline.md` 的「W5 后」节）。
- W6 后实测：`mvn -B verify` 1539 tests（1292 + 247）、0 skipped、JaCoCo 行覆盖 0.8507 / 0.8220（BRANCH 0.7389；新类 includes 聚合 0.9024 / 0.7893；`core.run` 0.8987 / 0.7938）；PIT `core.run` 1240 变异杀 762（61%，test strength 81%，48s）；真 MySQL 8 集成测试 26 用例 + `VersionInfoIT` 1 通过；225 env 键 / 9 SSE 事件 / 迁移 0011–0015 / 版本 0.6.0；SBOM 两模块 83/84 组件（compile/runtime，OSV 预查 0 漏洞）；release profile 本地打包通过，staging Gate 由 CI `release-dry-run` 验证（详见 `baseline.md` 的「W6 后」节）。
- `docs/releasing.md` v0 骨架：版本唯一来源、tag 规范、staging 消费者 Gate 设计与回滚说明（W6 补全）。

## [0.5.0] - 2026-12-29

独立仓库基线：由 `agent-base` 的 `feat/java-rewrite` 分支拆分而来（保留 240 个
Java 提交历史）。双 Maven 模块 `agent-base`（基座）与 `agent-base-memory`
（记忆子系统，对应 Python 独立包），特性面与 Python 0.5.0 对齐，HTTP wire
契约逐字节兼容（业务表 DDL 一致，可与 Python 版共用同一 MySQL 库；对话状态
快照表两侧各自管理）。权威清单：`README.md`（模块/配置/边界）与
`docs/reference-differences.md`（有意差异、Java 扩展、逐条锚点）。

### Added（Java 侧扩展，择要）

- 检索质量：keyword/vector 证据通道加权 RRF 融合（#53，golden 门
  recall@5 0.9167 / MRR 0.8658）、两段式召回精排（#37，默认关，
  短名单 min-max 归一 + spread 信息门）、高显著度召回豁免（#181）、
  去重余弦预筛（#38）、关键词/向量下推（#326/#327/#324）。
- LLM 弹性：回落链（#71）、自研熔断器（#72）、流式 idle 看门狗、
  per-model 窗口（#4）、token 修正系数（#340/L88）、上下文窗口压力仪表
  （#19）。
- 治理与护栏：per-user 限流（#78）、全局 run 并发闸门（#79）、
  SSE 可选超时（L82）、工具循环检测（#5）、工具结果外置 + 分页回读
  （#6/#23）、不可信结果标记（#84）、四域上下文预算（#15）、
  会话历史压缩（#328/#330）、敏感内容红线（#48）。
- 服务面：结构化错误码（#91）、审计过滤与复合游标（#160/#176/L89）、
  /health 组件化（MCP 可见 #29、pools 观测段 #81）、CORS 暴露
  X-Request-ID / Retry-After（#227）。

### Changed

- 成本治理模块整体下线（对齐 Python `44c5883`）：删除 `extensions/costmeter`
  （CostGovernor / CostMeter / CostLedger / RedisCostCounters）、`COST_*` 配置节
  与 `cost_usage` 表、invoke 的 429 `budget_blocked` 预算门、`/health` 的 `cost`
  组件、`/metrics` 的 `llm_cost_cny_total` 与 `estimated_input` 指标；残留
  `COST_*` env 按 Python `extra=ignore` 语义静默忽略。新增纯观测计数器
  `LlmMetrics`：`llm_tokens_total{profile,direction}` 与
  `llm_calls_total{profile}`（profile 封闭枚举 main/fast，direction 封闭枚举
  input/output，非法 profile 抛 `IllegalArgumentException`），`build_llm` /
  fallback 链 / 快档视图无条件挂载 `UsageSinks.llmMetricsSink`（只记不限）。
- ADR-014 miner 数据挖掘管线（对齐 Python `44c5883` / `69b9a83` / `9ce76d4`）：
  新增 `modules/miner/`（`MinerModule` + 五阶段图 `scope → discover → extract →
  merge → report`，入口 `route` 节点按 `stage`/`__continue__` 路由支持断点续跑）；
  `MINER_*` 配置节（`max_candidates=40` / `seed_query_count=6` /
  `extract_concurrency=4` / `fetch_max_chars=20000` / `fetch_tool_name=web_fetch` /
  `artifact_dir=./artifacts/miner` / `thin_extract_retry=true`）；结构化输出经
  JSON Schema 提示 + 平衡括号解析（`MinerStructured`）；抽取有界并发、同 URL
  抓取共享、锚定窗口、垃圾文本防护、薄记录补源、候选级旁路落表与收割；
  merge NFKC 去重 + `[冲突]` 披露 + 组内最低置信度；report 写 CSV（utf-8-sig）/
  JSON / Markdown 产物，空产出不写产物不标 `finished`；`POST
  /v1/agents/{module}/threads/{thread_id}/continue` 断点续跑端点（未知线程 404、
  忙线程 409、完成态空转零模型调用）；`TASK_ROUTING_*` 配置节与
  `core/TaskRouting` 规则判定，`mode=auto` 优先级 miner > planner > chat，
  `mode=chat` 显式绕过，miner 缺席静默降级；regenerate 空 message 回溯树上
  human 原文路由（账本 C5/C6），附件 id 去重（C8）且 regenerate 忽略新附件（C9）；
  invoke 空消息由 422 改为 400「消息不能为空」（对齐 Python，regenerate 放行）。
  同步新增 `SCHEDULER_*` / `RETENTION_*` 配置节（调度器实现见 W1.5 条目）。
- W1.3 token 效率目录（对齐 Python `1c027d0` / `615df7b` / `c5e3a82` / `266ea41` /
  `7adc9ca` / `bf89d5f` / `7c566ad`）：
  - 上下文引擎：`buildModelInput` 修剪边界轮对齐（#18）+ 工具边界向后扩界纳入配对
    `AIMessage(tool_calls)`；旧 `ToolMessage` 超出最近 2 轮折叠为占位副本（#32）；
    非末尾悬挂 `ai(tool_calls)` 剥除（parity-05）；`countMessageTokens` 计入
    `tool_calls` JSON（#20），tool 消息走 ASCII 0.3 系数（#21，仅字符估算器生效）；
    `EstimatingTokenCounter` 覆盖 CJK 七区段（C2）；新增 `MEMORY_SUMMARY_PREFIX` 与
    摘要贴尾块（#19，注入顺序 `[frozen, summary, recall, attachment, human]`）；
    `MemoryPort.composeContext` 删除死参数 `query`（#102）。
  - planner：execute 输入改为 `[恒定纪律前缀, 原始 human 对象, 变量贴尾]`（#3/#31/#54），
    `produced` 单独过 `buildModelInput`；synth 只发 `[SYNTH_SYSTEM, 子任务清单+原始 goal]`
    （#4/#55）；goal 恒取最后一条 human（#29）；check 空输出/过短原地重试一次（#47）；
    plan goal 截 2000 字符（#50）。
  - 记忆后台：`consolidateBatch` ≤5 候选单次 LLM 调用 + 序号 JSON 解析 + 单对象容错 +
    解析失败逐候选回退（#74，保留敏感红线/去重预筛扩展）；滚动摘要按
    `covered_message_count` 增量切片并写回新覆盖数（#76），新增
    `MEMORY_SUMMARY_MIN_NEW_MESSAGES` 门槛（#77）；画像合并紧凑 JSON（#78）；
    `EXTRACTION_PROMPT` 压缩（#83）；转写工具行截 120（#84）。
  - 装配与工具：writer 显式 `tools=[]`（#51）；`CHAT_ECHO_TOOL=true` 显式开启 echo
    样板工具（#13）；附件头只留文件名+格式（#15）；`web_search` docstring 压缩（#11）；
    `formatWebContext` 单条摘要截 240 + 总预算 4000 且去除 engine 标签（#30/#34）。
  - 质量基线：全量测试 1066 全绿（851 基座 + 215 记忆包）；JaCoCo 行覆盖门 0.78
    （双 bundle 实测 0.8189 / 0.8187）；`Version.VERSION` 语义化版本格式由测试守护（#115）。
- W1.4 缺陷猎捕修复（对齐 Python `1052c65` / `9855f62` / `fb24336` / `b0a036e` / `9ce76d4`）：
  - 配置：旧键 `LLM_HEALTH_PROBE_MODEL` 精确路由到 `observability.health_probe_model`（F2）；
    `requireFloat` 拒绝 inf/nan（F4）；`CHECKPOINTER_SQLITE_PATH` 空串拒绝（F5；W2.3 随 sqlite 后端移除）；
    `AGENT_MODULES` 非空且去重（F6）；点号键 `memory.enabled` 归位（F7）；宿主裸 `ENV`
    剔除（F8）；非 deepseek provider 必须显式 `LLM_BASE_URL`（F9）；dotenv/env 空串按未设置
    过滤（F10）；新增 `LLM_REQUEST_TIMEOUT_SECONDS`（默认 300，`LLM_MAIN_TIMEOUT` 兼容别名，X5）。
  - 数值与树：cosine 按各自 max|xi| 重缩放（1052c65）；`restoreSubtree` 目标不存在 404 +
    删除态祖先连带恢复（T2）；`claimThreadIndex` 并发消失重试后抛错（T3）；树锁后台续租
    （默认 TTL/3，锁易主停止、瞬时异常继续，T4/R3-3）；树写失败回滚本次新插索引行（C7）。
  - LLM/工具：确定性 4xx 不重试（X4，`LlmErrors`）；OpenAI SDK 内部重试归零（X2）；
    失败调用仍计 usage 次数（X6）；`PauseForApprovalException` 透传（X1）；`callAll`
    失败取消并发兄弟并透传暂停（R3-1）。
  - 记忆：首建摘要全量转写（W1）；embedder 运行时故障按降级门槛（W2）；kind 过滤 3×limit
    超取（W3）；摘要基线漂移重置（W4）；多候选单对象回退（W5）；批内 ADD 落库前强相似
    去重（W6，Java 侧追加词面重叠校验避免 RRF 相对排名误杀）；重摄取 embed 失败保留旧分块
    （W8）；单字中文查询子串加分（W9）；NaN salience 归 0.5（W10）；画像 id 超长 md5 折叠
    （R4-3）；列表排序 `memory_id DESC` 并列（R4-5）；MySQL 时间戳微秒精度（R4-7）。
  - 文件/路由/工具：`bindThread` 不覆写他人线程（S5）；SQLite 还原 `created_at`（S7）；
    上传文件名 255 上限（S8）；无主遗留附件仅撤销端点放行（R4-10）；MySQL filestore 补
    `thread_id` 索引（R4-2b）；附件截断提示带字符数（P05）；planner replan 保留 pending
    （P03/P11）、首次解析失败带反馈重试（P09）；单字查询相关性回退（P10）；`//`/`%` 除零
    可读错误（P12）；`formatWebContext` 条目粒度截断 + 省略标记（P13）；SSE 生产者兜底
    `Throwable`（S2）；CLI `--thread-id` 启动前校验（R2-06）。
  - N/A 登记：X3/X8/X10/P02（Java 无 tool_routing / verification / ToolResilience）、
    R2-10（无 python_repl）、W7（Java rerank 为本地 embedding 短名单）、R2-07（无 pydantic
    ValidationError，由 SettingsError/ThreadIdError exit 2 覆盖）。
- W1.5 事件触发器与保留期清理（对齐 Python ADR-007 / perf B2 / WP2 条目 19）：
  - 调度器：新增 `extensions/scheduler/`（`Scheduler` / `SchedulerJob` / `SchedulerError` /
    `JobRunners` / `SchedulerJobs` / `SchedulerHolder`）；`SCHEDULER_ENABLED` +
    `SCHEDULER_JOBS_JSON` 声明解析（`every_seconds` / `daily_at`，非法声明启动快速失败）；
    每任务独立 daemon 线程循环 + 连续失败指数退避（30s 起、封顶 1h）+ per-job
    `ReentrantLock` 互斥 + `trigger` 异步执行；`/health` 新增 `scheduler` 组件（未启用缺席，
    未运行或连续失败为 degraded）；`POST /v1/triggers/{job_name}`（鉴权先行、job 名
    `^[a-z][a-z0-9_]*$` 且 ≤64 → 422、调度器未启用 503、未知名 404、成功
    `{"triggered","status":"scheduled"}`）；`ServerConfiguration` 装配并启停调度器。
  - 内置任务：`noop`、`memory_nightly_capture`（thread_index 枚举 + checkpointer 快照 +
    `captureTurn(force=true)`，单线程失败隔离）、`miner_batch`（miner 模块缺席让位、
    完成态跳过、单目标失败隔离、目标哈希派生线程 id）、`thread_retention`（两道闸
    `RETENTION_ENABLED` / `RETENTION_DRY_RUN`、批量最久未活跃优先、删除前复核、树锁争用
    跳过、单条失败保留索引行）、`audit_retention`（`RETENTION_AUDIT_ENABLED` /
    `RETENTION_AUDIT_DAYS`，工具审计与记忆审计独立失败）；Redis 全局锁
    `lock:nightly_capture` / `lock:miner_batch` / `lock:thread_retention` /
    `lock:audit_retention`（抢不到让位，持锁期间 TTL/3 心跳续租）。
  - 存储与收口：新增 `core/ThreadDataPurger`（树写锁内删除 checkpointer 含 supervisor
    派生键、附件、树节点/指针、计划快照、记忆级联，索引行最后删）；`CoreStore.listIdleThreads`
    （SQL 按 `updated_at` 升序 + limit，内存后端空表）；`ToolCallRecord.createdAtMillis` +
    `ToolCallRecorder.deleteOlderThan`（memory 按创建时刻、sqlite 独立连接按 UTC
    `created_at`、mysql 短连接）；`MemoryStore.deleteOldOps` / `deleteOldVersions` 与
    `MemoryService.purgeAudit`。
  - 质量基线：全量测试 1169 全绿（940 基座 + 229 记忆包）；JaCoCo 双 bundle 行覆盖门通过
    （`All coverage checks have been met.`）。

- W2.1 API 响应提速（对齐 Python `68e771f` / `3582b38` / `32f05ad`）：
  - B3 embedding 单条查询缓存：新增 `CachedEmbedding` 装饰器（LRU + TTL 1h，键
    `model:sha256(text[:MAX_INPUT_CHARS])`，只缓存 `len(texts)==1`，失败不缓存，
    并发同键 `CompletableFuture` 去重，返回副本，`dims`/`probe` 委托）；
    `MEMORY_EMBEDDING_CACHE_SIZE` 默认 2048、0 关闭、负数报
    `MEMORY_EMBEDDING_CACHE_SIZE must be >= 0`。
  - B4 SSE 镜像异步有序：`SseStreams` 每流 `SseMirror` 有界队列（256）+ 单消费者
    线程 FIFO `publish`，队列满丢弃计数与限频告警，主流 `putAndMirror` 只 offer
    不等待 Redis，发布失败不中断，流结束 `shutdown` 停止镜像。
  - B1 文档解析 offload：Java Spring MVC 阻塞线程模型下上传解析在 servlet 线程
    执行，不阻塞 SSE/其他请求，无需异步化（登记差异）。
- W2.2 MySQL 修复（对齐 Python `13c5048` / `df17899`）：
  - `CoreStoreDdl` 三处 `TIMESTAMP(6)` 默认值补 `CURRENT_TIMESTAMP(6)`（避免
    MySQL 1067）；`plan_snapshots.cursor` 在 DDL/DML/SELECT 全部反引号（避免
    MySQL 8.0.3+ 1064）；`MySqlPools.jdbcUrl` 追加 `useAffectedRows=false` 显式
    锁定 FOUND_ROWS 口径；`MysqlCoreStore.fromSqlTs` 对 `Timestamp` 走微秒转换，
    `AbstractSqlCoreStore.toEpochSeconds` 改为微秒精度（对齐 Python `datetime.timestamp()`）。
  - 新增静态锁 `CoreStoreDdlTest`；MySQL 基准记录未在 Java 侧单独跑（复用 Python
    bench 场景，登记 N/A）。

- W2.3 移除 SQLite 后端（ADR-016，对齐 Python `c60f4b8` / `f5d87ef` / `e279be5` / `099b19a` / `8784d9b`）：
  - **Breaking**：默认 `CHECKPOINTER_BACKEND` 由 `sqlite` 改为 `mysql`；合法后端
    集合收敛为 `memory` / `mysql`；残留 `CHECKPOINTER_BACKEND=sqlite` 启动报迁移
    指引（设 `mysql` + `CHECKPOINTER_MYSQL_*`，见 `docs/deployment.md`；现有
    SQLite 数据不迁移）；删除 `CHECKPOINTER_SQLITE_PATH` 配置。
  - 删除 `SqliteCheckpointer` / `SqliteCoreStore` / `SqliteMemoryStore` /
    `SqliteUploadedFileStore` / `SqliteToolCallRecorder` 与 `sqlite-jdbc` 依赖；
    `AbstractSqlCoreStore` / `AbstractSqlMemoryStore` 简化为纯 MySQL（`REPLACE
    INTO` / `INSERT IGNORE INTO`、`seq DESC` tiebreak、移除 FTS 同步钩子）；
    `CoreStoreDdl` / `MemoryDdl` / `UploadedFileStores` / `ToolCallLoggers` 删除
    SQLite DDL；`AbstractSqlMemoryStore.toBlob` 兼容 `java.sql.Blob`。
  - `CoreStoreDdl` 新增 `outbox_events` / `task_idempotency`（对齐 alembic 0012）
    与 `MYSQL_MIGRATIONS`（0011 drop `cost_usage`、0012 中间件表）；`MysqlCoreStore`
    经 `SchemaMigrations` 记录到 `core_schema_versions`（已应用跳过、失败 fail-fast）。
  - 测试层改用 H2 MySQL 兼容模式（test scope）覆盖 `AbstractSql*` SQL 层，替代
    已删除的 SQLite 测试；生产运行时仍只用 MySQL。

- W2.4 保留期收口（对齐 Python `46acd3d` / `f82b3d4` / `2211721` / `cad74a7`）：
  - `ThreadDataPurger` 成为 DELETE 端点与 `thread_retention` 的唯一收口：
    `AgentsRoutes.deleteThread` 改为调用 `ThreadDataPurger.purge(runtime,
    fullThreadId, purgeMemories)`，树锁争用 `TreeBusyError` 转 503
    `thread_busy`；树锁内级联 checkpointer（含 supervisor 派生键）、附件、
    树节点/指针、计划快照、记忆级联，索引行最后删；`purgeMemories` 保留
    Java 侧 #172 扩展（默认保留跨会话记忆，`purge_memories=true|1` 才连
    memories 一起删）。
  - `thread_retention` / `audit_retention` 的配置默认值、Redis 全局锁、复核
    活跃、单条失败隔离、树锁跳过、`listIdleThreads`、`deleteOlderThan`、
    `purgeAudit` 已在 W1.5 落地；本波收口 DELETE 端点并更新级联顺序测试。

- W2.5 日志外送队列（ADR-015，对齐 Python `2cf721d` + WP3 增强）：
  - 新增 `extensions/logqueue`：`LOG_QUEUE_*` 配置节（默认关闭；`LOG_QUEUE_VHOST`、
    `LOG_QUEUE_RETENTION_DAYS`、production 占位密码拒绝、URL scheme / 名称 /
    vhost / 正值校验）；Logback appender `agent_base.logqueue` 补 `request_id`
    → 一行 JSON（`ts/level/logger/request_id/trace_id/thread_id/user_id/message/
    exc_info/host/pid`，message/exc_info 截断 65536 + `…[truncated]`，孤立代理
    字符 JSON unicode 转义）→ 有界队列 → 后台线程 `log-queue` 凑批发布 +
    publisher confirm + 退避重连；连不上不阻塞启动；`/health` `log_queue`
    组件；`/metrics` `log_queue_*`（含 `log_queue_ready` 深度缓存）。
  - 独立日志消费主类 `entrypoints.logconsumer.LogConsumerMain`（`--out` /
    `--batch-size` / `--once` / `--max-write-failures` / `--quiet`）；`JsonlSink`
    按本地日期写盘、孤立代理字符转义、`LOG_QUEUE_RETENTION_DAYS` 清理；写盘
    失败上限 5 次后 ack 丢弃并告警；持续模式断线/首连失败退避重连。
  - 新增 `com.rabbitmq:amqp-client` 依赖（版本随 Spring Boot BOM）；compose
    增加 `rabbitmq:4-management` 的 `logqueue` 服务（app 只等 `service_started`）；
    `.env.example` 与 `docs/deployment.md` §4c 补齐；`docs/reference-differences.md`
    登记 W2.5/W2.6。
  - 质量基线：全量测试 1224 全绿（992 基座 + 232 记忆包）；JaCoCo 双 bundle
    行覆盖门通过（0.8352 / 0.8207）。
- W2.6 其他项：文档解析 offload 在 Java Spring MVC 阻塞模型下已满足（W2.1
  登记）；SSE 镜像异步有序已在 W2.1 落地；`purge_thread_data` 抽取已在 W2.4
  落地；tests/CI 的 Python 专属项登记 N/A。


### Changed（Wave 4：收口与验收）

- **版本统一 0.5.0**：父 POM、`agent-base`、`agent-base-memory`、`Version.VERSION`、
  `Dockerfile`、`README.md`、`docs/deployment.md` 全部从 0.3.0 升到 0.5.0，
  与 Python `pyproject.toml` 0.5.0 对齐；`CHANGELOG.md` 归档为 `[0.5.0] - 2026-12-29`。
- **文档收口**：`docs/reference-differences.md` 登记 W3.1（中间件 WP0–WP4 + D1/D4
  差异与已知限制）与 W4.1（验收结果）；`docs/deployment.md` 补齐 §4b–§4h；
  `docs/adr/017-rabbitmq-task-queue.md` 记录 RabbitMQ 客户端选型与 D1=A 决策；
  `README.md` 增加「中间件与运维（Wave 3）」与独立 worker 运行示例。
- **错误码修正**：幂等重复键 409 从 `thread_busy` 改为专用
  `idempotency_conflict`（`ErrorCode` 新增枚举值，Java 侧扩展；`MiddlewareFiltersTest`
  补断言）。
- **端到端验收**：
  - 消息树 `scripts/e2e_tree_check.py` 主流程 16 项全 PASS（memory 后端 +
    mock LLM）；MySQL 后端（本机 MySQL 5.7.44 临时库）主流程 16 项 + 重启
    持久化阶段 6 项全 PASS（树/指针/元数据/历史跨重启存活与续聊）。
  - 中间件冒烟（本地 Redis 7.x）：限流 429 + `Retry-After: 60`、幂等重复键
    409（`idempotency_conflict`）、不同键 200；`/v1/ops/status` 返回队列/
    outbox/缓存/锁快照；`/metrics` 含 `redis_commands_total` 等指标。
  - MySQL 5.7.44 上 Java 侧 `CREATE TABLE IF NOT EXISTS` 自举成功，`/health`
    `mysql=ok`；`outbox_events`/`task_idempotency` DDL 与 Python alembic 0012
    逐列对齐。Python alembic 双链要求 MySQL ≥ 8.0.19（本机 5.7 的 JSON 默认值
    语法不兼容），故「Python alembic 先建表 → Java 复用」未在本机 5.7 上执行，
    登记为环境限制。
- **未做活体验证**：本机 Docker daemon 未运行，RabbitMQ 任务队列/日志外送
  未做真实 broker 集成；`TaskWorkerMain --once` 实际消费与拓扑声明未做活体
  验证（单测用 Mockito/Fake 替身覆盖）。`java-dependency-check` 在未配置
  `NVD_API_KEY` 时跳过（CI 绿但真实依赖审计门未执行）。
- **清理**：临时 MySQL 验收库已删除；验收服务与 mock LLM 已停止；`~/.capy/work`
  临时文件清理。

### Added（Wave 3：中间件 WP0–WP4 + D1/D4）

对齐 Python 仓库 `4d4bf81`..`3c3316e`（WP0 配置节/测试替身、P0 run lock 与
MySQL 池、WP1 Redis 协调层、WP2 MySQL 数据层、WP3 RabbitMQ 任务队列、
WP4 可观测性/安全/运维收口、D1/D4 内嵌 worker 与客户端选型）。

- **WP0 配置节与默认关闭纪律**：`Settings` 新增 `MYSQL_POOL_*`、
  `RATE_LIMIT_*`、`IDEMPOTENCY_*`、`RETENTION_AUDIT_*`、`TASK_QUEUE_*`
  配置节（默认关闭/不覆盖既有默认；production 拒绝占位密码）；`.env.example`
  补齐全部键；`FakeRedisService` 扩展 `rateLimitAllow`/`pipeline`。
- **P0 run lock 与 MySQL 池**：`core/graph/RunLocks` 统一 run/compact 锁
  （Redis `lock:run:{thread_id}` 非阻塞 `SET NX PX` + token + Lua 安全释放 +
  TTL/3 续租，Redis 缺席/故障回退进程内 `ReentrantLock`；`CompiledGraph`
  run 与 `compactThread` 共用）；`core/RedisKeys` 集中键命名；
  `MySqlPools` 共享池工厂（`MYSQL_POOL_*` 解析、组件级覆盖、池指标
  `mysql_pool_*`、`isRetryableMysqlError`/`runWithRetry` 3 次指数退避：
  读重试 1213/1205/2006/2013，写仅 1213/1205）；`MysqlCoreStore` /
  `MysqlMemoryStore` 接入重试；`MysqlUploadedFileStore` 改共享池。
- **WP1 Redis 协调层**：`entrypoints/server/MiddlewareFilters` 新增
  `RateLimitFilter`（按 user + 归一化路径 Lua 令牌桶，429 + `Retry-After`，
  `RATE_LIMIT_FAIL_OPEN`）与 `IdempotencyFilter`（`Idempotency-Key`，
  `SET NX EX` 占位、重复 409、5xx/异常释放、Redis 故障 fail-open）；
  `CachedEmbedding` Redis 二级缓存（`emb:{model}:{sha256}`，TTL 3600s ±10%
  抖动，重建锁防击穿，故障回退本地 LRU）；快照缓存 TTL 抖动与命中/未命中/
  错误计数；`Metrics` 新增 `CacheMetrics`/`LockMetrics`/`RedisMetrics`/
  `CounterMetrics` 并接入 `/metrics`；`RedisService` 新增 `rateLimitAllow`
  Lua 与 `pipeline()`；compose Redis `--maxmemory-policy noeviction`。
- **WP2 MySQL 数据层**：`claimOrGetThreadIndex` 一次往返；`listNodes` 支持
  `afterSeq`/`limit`，`GET /threads/{tid}` 分页 + `next_cursor`；批量写
  `putChunks`/`upsertMemories`/`recordOps` 多行 REPLACE/INSERT（每批 ≤200）；
  `listBlocksFor` 单查询；`MemoryService` 检索缓存版本；`UploadedFileStore`
  列裁剪 `_SELECT_META`/`_SELECT_TEXT`/`_SELECT_FULL` 与 `getMany(mode)`；
  `outbox_events`/`task_idempotency` 表（迁移 0012 + 运行时 DDL + CoreStore
  方法，MySQL/内存后端）；审计/版本保留期任务；请求体上限按端点（默认
  10MB、上传 50MB、invoke/continue/resume 1MB）；`LLM_MAX_CONCURRENCY`
  接入弹性 LLM；compose MySQL 慢查询日志（`long_query_time=0.2`）；
  `scripts/backup_mysql.sh`；`docs/deployment.md` §4f。
- **WP3 RabbitMQ 任务队列与事件总线（ADR-017）**：新增
  `extensions/taskqueue`（`TaskQueue`/`TaskWorker`/`TaskHandlers`/
  `TaskMessage`/`TaskQueueError`）与 `entrypoints/worker/TaskWorkerMain`；
  拓扑 `agent-base.tasks`（direct）、`agent-base.events`（topic）、
  `agent-base.dlx`、四个任务队列、`dlq.*`、`retry.<task_type>.<delay>s`；
  `TASK_QUEUE_TASK_TYPES` 白名单、payload 脱敏/截断（16KB）、入队失败回退
  进程内；worker 手动 ack + `task_idempotency` 消费幂等 + 单任务超时 +
  TTL 重试/死信 + 断线重连 + 优雅停机；`--once`/`--queues`；消息属性
  `delivery_mode=2`/`content_type`/`message_id`/`timestamp`/`headers`；
  `/health` `rabbitmq` 组件、`/metrics` `task_queue_*` 与
  `rabbitmq_queue_*`；compose `worker` profile 与 `TASK_QUEUE_URL`；
  `docs/deployment.md` §4g、`docs/adr/017-rabbitmq-task-queue.md`。
- **WP4 可观测性、安全与运维收口**：`/health` 新增 `mysql` 组件（共享池
  探活，池缺席回退 checkpointer）；`/metrics` `METRICS_TOKEN` Bearer 鉴权；
  `MemoryMetrics` 封闭 `MEMORY_OPS`、`CacheMetrics`/`LockMetrics` 封闭枚举
  与 `snapshot()`；慢请求告警（`SLOW_REQUEST_THRESHOLD_SECONDS`，SSE 不告警）；
  `MemoryService.healthProbe` 5s 缓存；CORS 方法/请求头白名单；gzip 压缩
  （文本/JSON ≥1024 字节，SSE 不压缩）；W3C `traceparent` → `X-Trace-ID`、
  日志 `trace_id/thread_id/user_id`、任务/事件 headers；`/threads/{tid}/tool-calls`
  与 `/v1/memory/audit` 支持 `offset`/`since`/`until` 与 `next_offset`
  （tool-calls 另返回 `total`）；新增只读 `GET /v1/ops/status`；
  `CoreStore.countPendingOutboxEvents`；`MemoryTools` 检索结果缓存（TTL 30s、
  容量 512、写操作与版本变化失效，命中时补发 sources 事件）；
  `MEMORY_AUTH_SECRET` 多密钥轮换；`scripts/audit_sql_injection.py`；
  上传扫描钩子（异常拒绝 400 不落库）；production 拒绝 MySQL 占位密码
  `agent`；`docs/deployment.md` §4h。
- **D1/D4 收口**：`TASK_QUEUE_EMBEDDED_WORKER=true` 默认内嵌 worker（Spring
  生命周期先停 worker 再关运行时；`false` 时用独立 worker）；Java 侧
  RabbitMQ 客户端选型 `com.rabbitmq:amqp-client`（随包，无额外安装步骤）；
  Python 3.11/aio-pika 在 Java 登记 N/A。
- **测试**：新增 `SettingsWave3Test`、`RunLocksTest`、`MiddlewareFiltersTest`、
  `RedisWave3Test`、`CachedEmbeddingRedisTest`、`CoreStoreWave3Test`、
  `MySqlPoolsRetryTest`、`MemoryStoreWave3Test`、`MemoryToolsCacheTest`、
  `TaskQueueTest`、`TaskWorkerTest`、`TaskHandlersTest`、
  `AuthSecretRotationTest`、`ObservabilityTraceTest`、`WebFiltersTraceTest`、
  `SystemRoutesMetricsTokenTest`、`SystemRoutesOpsStatusTest`、
  `FilesRoutesScanTest`、`UploadedFileStoreModeTest`、`MySqlPoolsConfigTest`、
  `TaskWorkerMainTest`、`ServerConfigurationWave3Test` 等；全量 `mvn verify`
  与 JaCoCo 双 bundle 覆盖门通过。

### 显式未迁移（启动期专项报错，非静默缺席）

- `python_repl` 工具（exec 级隔离语义未承诺）、DuckDuckGo 搜索引擎
  （走 Tavily）、MCP websocket transport（stdio / streamable HTTP /
  SSE 可用）。

