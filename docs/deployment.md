# 部署与配置

本仓库是 `agent-base` 的 Java 21 / Spring Boot 4 实现。对外配置契约与
Python 版保持一致（同一份 `.env` 键名与语义），业务表 DDL 逐条对齐，可与
Python 版共用同一个 MySQL 库（对话状态快照表 `ab_thread_states` 由 Java 侧
自行管理）。

## 1. 运行形态

| 形态 | 入口 | 说明 |
| --- | --- | --- |
| CLI | `java -jar agent-base/target/agent-base-0.6.0-exec.jar --message "你好"` | 单轮 / 交互式 / 恢复会话（`--module`、`--thread-id`、`--version`） |
| SSE 服务 | `java -jar agent-base-memory/target/agent-base-memory-0.6.0-exec.jar --server` | 默认 8000 端口；完整部署形态（基座 + 记忆包） |
| 容器 | `docker build -t agent-base-java .` | 多阶段构建，非 root（uid/gid 10001），HEALTHCHECK `/health` |
| Compose | `docker compose up --build` | MySQL 8.0 + Redis 7.4 + RabbitMQ（`logqueue`，可选）+ app（读取 `.env`）；`--profile worker` 起独立任务 worker |

> 只装基座（`agent-base-0.6.0-exec.jar`）时 `/v1/memory` 返回 404，对应
> Python「只装基座」语义；日常部署使用 `agent-base-memory` 的 exec jar。

## 2. 前置依赖

- **JDK 21**（编译与运行；`pom.xml` 的 `maven.compiler.release=21`，enforcer
  要求 Java ≥ 21、Maven ≥ 3.8）。
- **Maven 3.9+**（项目级 `mvn-settings.xml` 提供阿里云 https 镜像与本地仓库
  配置；不修改用户全局 `~/.m2/settings.xml`）。
- **MySQL 8.0**（生产持久化推荐；`CHECKPOINTER_BACKEND=mysql` 时必需）。
- **Redis 7.4**（默认开启，承载 nonce 防重放、分布式锁、SSE 镜像等治理状态；
  `REDIS_ENABLED=false` 时回退进程内实现，单进程行为不变）。
- **RabbitMQ 4.x**（可选，日志外送队列 ADR-015 与任务队列 ADR-017 共用；
  `LOG_QUEUE_ENABLED=false` / `TASK_QUEUE_ENABLED=false` 默认关闭时不连接、
  不起线程、不挂 appender）。

Windows Git Bash 下若 `mvn` 脚本因路径问题启动失败，请显式设置 `JAVA_HOME`
指向 JDK 21 并改用 `mvn.cmd`：

```bash
export JAVA_HOME='C:\Program Files\Java\jdk-21'
export PATH="/c/Program Files/Java/jdk-21/bin:$PATH"
MSYS_NO_PATHCONV=1 mvn.cmd -B -s mvn-settings.xml verify
```

## 3. 配置（`.env`）

```bash
cp .env.example .env
# 至少填写 LLM_API_KEY；生产环境还需 MEMORY_AUTH_SECRET、MySQL 连接项等
```

配置键与 Python 版逐项一致，完整清单与注释见 [`.env.example`](../.env.example)。
关键配置节：

- **LLM**：`LLM_PROVIDER` / `LLM_API_KEY` / `LLM_BASE_URL` / `LLM_MODEL`；
  快档 `LLM_FAST_*`；回落链、熔断、超时等 Java 侧扩展见 `.env.example` 注释。
- **持久化**：`CHECKPOINTER_BACKEND`（支持 `memory` / `mysql`，默认 `mysql`；
  ADR-016 起 `sqlite` 已移除，残留旧值启动报迁移指引）、
  `CHECKPOINTER_MYSQL_*`、`MYSQL_*`、`MEMORY_MYSQL_*`。
- **Redis**：`REDIS_ENABLED`（默认 `true`，启用即承诺——连不上拒绝启动）、
  `REDIS_URL`、`REDIS_PASSWORD`、`REDIS_KEY_PREFIX` 等。
- **记忆**：`MEMORY_ENABLED`、`MEMORY_AUTH_SECRET`、`MEMORY_EMBEDDING_*`（含
  `MEMORY_EMBEDDING_CACHE_SIZE`，默认 2048，0 关闭）等。
- **服务**：`AGENT_MODULES`、`CORS_ORIGINS`、`RATE_LIMIT_PER_MINUTE`、
  `AGENT_RUN_CONCURRENCY`、`AGENT_SSE_TIMEOUT_SECONDS` 等。
- **工具**：`TOOLKIT_ENABLED`（`current_time/calculator/json_query/web_search`；
  `python_repl` 未迁移，启用会启动报错）、`SEARCH_ENGINE_PRIORITY`（仅
  `tavily`；`duckduckgo` 未迁移）、`MCP_ENABLED` / `MCP_SERVERS_JSON`。
- **日志外送**：`LOG_QUEUE_ENABLED`（默认 `false`）、`LOG_QUEUE_URL`、
  `LOG_QUEUE_PASSWORD`、`LOG_QUEUE_VHOST`、`LOG_QUEUE_RETENTION_DAYS` 等，
  见 §4c。
- **限流 / 幂等**：`RATE_LIMIT_ENABLED`（默认 `false`）、
  `RATE_LIMIT_REQUESTS_PER_MINUTE`、`RATE_LIMIT_BURST`、`RATE_LIMIT_FAIL_OPEN`、
  `RATE_LIMIT_PROTECTED_PREFIXES`；`IDEMPOTENCY_ENABLED`（默认 `false`）、
  `IDEMPOTENCY_TTL_SECONDS`、`IDEMPOTENCY_PROTECTED_PREFIXES`，见 §4b。
- **任务队列**：`TASK_QUEUE_ENABLED`（默认 `false`）、`TASK_QUEUE_URL`、
  `TASK_QUEUE_TASK_TYPES`、`TASK_QUEUE_EMBEDDED_WORKER`（默认 `true`）等，
  见 §4g。
- **保留期**：`RETENTION_*`（线程与审计/版本表清理，默认关闭、默认 dry-run），
  见 §4d / §4e。
- **可观测与安全**：`METRICS_TOKEN`、`SLOW_REQUEST_THRESHOLD_SECONDS`、
  `MEMORY_AUTH_SECRET`（支持逗号分隔多密钥轮换），见 §4h。

### 生产环境快速失败

`ENV=production` 时，缺少 `LLM_API_KEY`、记忆开启却缺 `MEMORY_AUTH_SECRET`、
`CORS_ORIGINS="*"`、MySQL 连接项不全、使用占位密码等都会拒绝启动。不要
在生产环境放宽这些校验。

## 4. 数据库与表结构

- Java 侧**没有 alembic**：MySQL 表结构由各存储后端在首次操作时惰性自举
  （`CREATE TABLE IF NOT EXISTS` 幂等；`thread_index` / `plan_snapshots` /
  `message_nodes` / `tree_pointers` / `outbox_events` / `task_idempotency` /
  `uploaded_files` / `tool_call_records` / 记忆六表等），与 Python 的 alembic
  链（含 `0010_message_tree` / `0011_drop_cost_usage` /
  `0012_middleware_tables`）保持对齐。core store 的 0011/0012 迁移经
  `SchemaMigrations` 记录到 `core_schema_versions`（已应用跳过、失败
  fail-fast）。
- ADR-016 起 SQLite 后端已移除：`CHECKPOINTER_BACKEND=sqlite` 与
  `CHECKPOINTER_SQLITE_PATH` 不再合法；既有 SQLite 数据文件不自动迁移
  （需手工清理或自行搬运到 MySQL）。
- 对话状态快照存于 Java 自有的 `ab_thread_states` 表（JSON 快照，带版本头
  `v=1`；MySQL 侧损坏行仅 ERROR 日志后原行保留，无隔离表），不读写
  LangGraph 的 msgpack superstep 表。
- 与 Python 版共用同一 MySQL 库时，业务表可共享；`ab_thread_states` 与
  LangGraph checkpoint 表各自独立管理。
- 数据库账号建议最小权限：应用账号只需业务表的读写权限；审计/账本表
  （如 `tool_call_records`）为只追加表，可收紧 UPDATE/DELETE 权限。

## 4b. Redis 共享层（ADR-012，默认开启）

`REDIS_ENABLED=true`（默认）时，治理状态跨 worker 共享：

| 能力 | Redis 承载 | 语义 |
| --- | --- | --- |
| nonce 防重放 | `nonce:{user_id}:{nonce}`（`SET NX EX 2×窗口`） | 跨 worker 重放被拒；Redis 故障回退进程内 LRU |
| 同线程运行互斥 | `lock:run:{thread_id}`（`SET NX PX` + token + Lua 安全释放 + TTL/3 续租） | 多 worker 下同线程并发 invoke 第二个得 409；Redis 故障拒绝请求（503），不静默降级 |
| 记忆捕获锁 | `lock:capture:{user_id}`（`SET NX PX` + token + Lua 安全释放） | 同用户捕获跨进程串行；等待超时跳过本轮（下一轮补上），不死等 |
| 注入快照缓存 | `snap:{thread_id}/{user_id}/{agent_id}`（TTL 限界，±10% 抖动） | 冻结注入段跨 worker 逐字节一致；命中/未命中/错误进指标 |
| embedding 查询缓存 | `emb:{model}:{sha256}`（TTL 3600s ±10% 抖动；重建锁 `lock:emb:{sha256}`） | 多 worker 共享命中；Redis 故障回退本地 LRU；防击穿 |
| 限流（默认关闭） | `rl:{route_template}:{user_id}`（Lua 令牌桶） | 按认证主体 + 路由模板限流；超限 429 + `Retry-After`；Redis 故障按 `RATE_LIMIT_FAIL_OPEN` 回退进程内或放行 |
| 幂等键（默认关闭） | `idem:{user_id}:{key}`（`SET NX EX` 占位 + owner token 条件写回/释放） | 按认证主体隔离；重复键 409；5xx/429/异常释放占位；Redis 故障 fail-open 且不写回 |
| 夜间捕获批 / 保留期 | `lock:nightly_capture` / `lock:miner_batch` / `lock:thread_retention` / `lock:audit_retention` | 多实例只跑一份，其余让位 |
| SSE 事件镜像 | Pub/Sub 频道 `sse:{thread_id}` | invoke/resume 事件 best-effort 双写；只读观察端点跨实例订阅（at-most-once，主链路不受影响） |

启用即承诺：连接失败即拒绝启动（不静默降级成"假共享"）。键统一拼
`REDIS_KEY_PREFIX`（默认 `agent_base:`）。`/health` 出现 `components["redis"]`。

部署要点：

1. **maxmemory-policy 用 `noeviction`**（compose 已配置）：`volatile-lru`
   会淘汰带 TTL 的锁/nonce，导致互斥失效或重放窗口被绕过；内存不足时
   宁可写入报错并告警，也不要静默丢治理状态。缓存与治理状态如需隔离，
   拆到不同实例/DB。
2. **ACL（生产建议）**：为应用创建受限用户，只允许 `~agent_base:*` 键前缀
   与所需命令（`get/set/del/expire/eval/evalsha/script|load/scan/publish/subscribe/ping`），
   禁用 `flushall/keys/config` 等管理命令；示例：
   `ACL SETUSER agent_app on >密码 ~agent_base:* +@read +@write +@pubsub +eval +evalsha +script|load +ping -@dangerous`。
3. **巡检**：定期执行 `redis-cli --bigkeys` 与 `redis-cli --hotkeys`
   （需 `maxmemory-policy` 非 `noeviction` 时 hotkeys 才可用，可临时在从库
   或维护窗口执行）；关注大 key（>1 MB）与热 key（QPS 显著高于均值）。
4. **限流 / 幂等**（默认关闭，开启即纳入测试矩阵）：
   - `RATE_LIMIT_ENABLED=true`、`RATE_LIMIT_REQUESTS_PER_MINUTE`（默认 60）、
     `RATE_LIMIT_BURST`（默认 10）、`RATE_LIMIT_FAIL_OPEN`（默认 true）、
     `RATE_LIMIT_PROTECTED_PREFIXES`（默认 `/v1/agents/`）。
   - `IDEMPOTENCY_ENABLED=true`、`IDEMPOTENCY_TTL_SECONDS`（默认 300）、
     `IDEMPOTENCY_PROTECTED_PREFIXES`（默认 `/v1/agents/`）；客户端在
     写请求上带 `Idempotency-Key` 头。
   - 分级降级口径见 `docs/adr/012-redis-shared-state.md` 决策 8（Python 仓库）。

## 4c. 日志外送队列（ADR-015，可选，默认关闭）

服务可以把每条日志记录（带 `request_id`）异步外送到 RabbitMQ，由一个独立的
消费程序取出、确认、写 JSONL。**默认关闭**：`LOG_QUEUE_ENABLED` 未设置或为
`false` 时不建立连接、不起线程、不挂 appender，行为与没有这个功能时完全
一致。控制台日志不受影响，仍是同步写入。

| 环节 | 组件 | 说明 |
| --- | --- | --- |
| 外送 | `extensions/logqueue` | root logger 上的 Logback appender `agent_base.logqueue`：补 `request_id` → 序列化成一行 JSON → 入进程内有界队列；后台线程 `log-queue` 凑批、发布、等 publisher confirm |
| 队列 | RabbitMQ 4.x | 持久化 direct 交换机 `agent-base.logs` —routing key `app`→ 持久化队列 `agent-base.logs.app` |
| 消费 | `entrypoints.logconsumer.LogConsumerMain` | 独立进程：取一批 → 追加写 `logs/agent-base-YYYYMMDD.jsonl` → 整批确认 |

启用步骤：

1. 起 RabbitMQ（本机，端口只绑 127.0.0.1）：

   ```bash
   docker run -d --name agent-base-logqueue -p 127.0.0.1:5672:5672 -p 127.0.0.1:15672:15672 \
     -e RABBITMQ_DEFAULT_USER=agentbase -e RABBITMQ_DEFAULT_PASS=agentbase \
     -v agent-base-logqueue-data:/var/lib/rabbitmq rabbitmq:4-management
   ```

   管理界面 http://localhost:15672。`agentbase` / `agentbase` 只是本地开发的
   占位凭据；账号环境变量只在数据卷首次初始化时生效。这条命令不带重启策略：
   Docker 重启之后容器是停止状态，执行 `docker start agent-base-logqueue`。
2. Java 侧 RabbitMQ 客户端（`com.rabbitmq:amqp-client`）已随包提供，无需额外
   安装依赖。
3. `.env` 设 `LOG_QUEUE_ENABLED=true`，重启服务。
4. 另开终端运行消费程序（完整部署形态的 exec jar 已包含基座类）：

   ```bash
   java -Dloader.main=io.github.paopaonb666.agentbase.entrypoints.logconsumer.LogConsumerMain \
     -cp agent-base-memory/target/agent-base-memory-0.6.0-exec.jar \
     org.springframework.boot.loader.launch.PropertiesLauncher
   ```

   参数：`--out`（输出目录，默认 `./logs`）、`--batch-size`（默认 100，同时
   作为 prefetch）、`--once N`（处理满 N 条后退出）、`--max-write-failures N`
   （默认 5）、`--quiet`（不逐条打印）。它读服务同一个 `.env` 里的
   `LOG_QUEUE_*`。

运维要点：

1. **连不上不阻塞启动**（与 Redis 的"启用即承诺"刻意相反——日志是旁路
   数据）：broker 不可达时服务照常启动、请求照常成功；`/health` 里
   `log_queue` 为 `error`、整体 `degraded`、HTTP 仍 200；控制台每 30 秒最多
   一条重连告警。broker 恢复后自动重连并补发。
2. **消费程序可随时停**：停掉期间日志在队列里积压（管理界面 Queues 页的
   Ready 数上升），重启后继续消化、文件补齐。RabbitMQ 重启期间消费程序
   不退出——按 1、2、4… 秒（封顶 30 秒）退避重连，恢复后自动续上；要它
   有界运行（出错即退出）用 `--once N`。
3. **送达语义**：服务到进程内队列这一段是至多一次——队列满（持续过载）时
   计数丢弃，进程被强杀时内存里的丢失；之后两段是至少一次——断线后整批
   重发，JSONL 里可能出现重复行。`/metrics` 的 `log_queue_dropped_total`
   与 `log_queue_pending` 可观测。
4. **生产环境**：`ENV=production` 下启用时不得沿用占位密码（启动失败）——
   用 `LOG_QUEUE_PASSWORD` 覆盖，或改 `LOG_QUEUE_URL`。含密码的 URL 不进
   任何日志、报错或文档。
5. **compose**：`docker compose up` 会一并起 `logqueue` 服务（RabbitMQ），
   app 通过容器内地址覆盖 `LOG_QUEUE_URL`；app 对它只依赖"已启动"，不等
   健康检查——队列没起来不挡服务启动。

## 4d. 对话保留期清理（perf B2，默认关闭）

调度任务 `thread_retention` 按 `thread_index.updated_at` 找出超过
`RETENTION_MAX_IDLE_DAYS` 天未活跃的线程，删除其全部数据——与
`DELETE /v1/agents/{module}/threads/{id}` 同一个收口（对话状态、消息树、
附件、计划快照、线程级记忆摘要与分块；**跨会话记忆保留**）。

| 开关 | 默认 | 含义 |
| --- | --- | --- |
| `RETENTION_ENABLED` | `false` | 总闸。声明了任务也不执行，除非显式打开 |
| `RETENTION_DRY_RUN` | `true` | 只读演练：逐条打日志，不删任何东西 |
| `RETENTION_MAX_IDLE_DAYS` | `90` | 闲置多少天算过期 |
| `RETENTION_BATCH_SIZE` | `50` | 单次运行的线程数上限（最久未活跃的先处理） |

启用步骤：`RETENTION_ENABLED=true` 且保持 `RETENTION_DRY_RUN=true`，在
`SCHEDULER_JOBS_JSON` 声明
`{"name":"retention","type":"thread_retention","schedule":{"daily_at":"03:30"},"params":{}}`；
确认日志 `thread_retention: [dry-run] 将删除线程 …` 后，再设
`RETENTION_DRY_RUN=false`。多实例经 Redis 全局锁 `lock:thread_retention`
去重；单条失败不中断批次，正有在途写的线程（树锁争用）本轮跳过。

## 4e. 审计/版本表保留期清理（WP2 条目 19，默认关闭）

工具调用审计（`tool_call_records`）与记忆操作/版本史（`memory_ops`、
`memory_versions`）按 `created_at` 删除超过 `RETENTION_AUDIT_DAYS` 天的记录：

| 开关 | 默认 | 含义 |
| --- | --- | --- |
| `RETENTION_AUDIT_ENABLED` | `false` | 总闸；关闭时任务只打 warning 不执行 |
| `RETENTION_AUDIT_DAYS` | `90` | 保留天数（必须 ≥ 1） |
| `RETENTION_DRY_RUN` | `true` | 与线程保留期共用：只打日志确认范围，不删数据 |

启用步骤：`RETENTION_AUDIT_ENABLED=true` 并保持 `RETENTION_DRY_RUN=true`，
在 `SCHEDULER_JOBS_JSON` 声明
`{"name":"audit_retention","type":"audit_retention","schedule":{"daily_at":"03:45"},"params":{}}`；
确认日志后设 `RETENTION_DRY_RUN=false`。多实例经 Redis 全局锁
`lock:audit_retention` 去重；工具审计与记忆审计各自独立失败，不互相阻塞。

## 4f. 慢查询与备份恢复（WP2 条目 20/25）

**慢查询**：`docker-compose.yml` 的 `mysql` 服务已开启
`--slow_query_log=1 --long_query_time=0.2`，日志写入容器内
`/var/lib/mysql/slow.log`。排查步骤：

```bash
docker compose exec mysql cat /var/lib/mysql/slow.log
docker compose exec mysql mysql -uroot -p -e "SHOW GLOBAL STATUS LIKE 'Slow_queries'"
```

对慢查询用 `EXPLAIN` 复核执行计划。非 compose 部署可在 `my.cnf` 加同样的
`slow_query_log` / `long_query_time` 参数。

**备份**：每日全量逻辑备份（RPO 24h；需要更低 RPO 时开启 binlog 并保留
binlog 归档）：

```bash
MYSQL_HOST=127.0.0.1 MYSQL_USER=root MYSQL_PASSWORD=... MYSQL_DATABASE=agent_base \
  scripts/backup_mysql.sh
```

脚本使用 `--single-transaction` 做 InnoDB 一致性快照（不锁表），凭据写入
临时 defaults 文件（600 权限、退出即删），先写临时文件并 `gzip -t` 校验后
原子 rename；`BACKUP_DIR`（默认 `./backups/mysql`）与 `BACKUP_KEEP_DAYS`
（默认 7）可调。恢复：

```bash
gunzip -c backups/mysql/agent_base-YYYYMMDD-HHMMSS.sql.gz | \
  mysql -h 127.0.0.1 -u root -p agent_base
```

建议每季度做一次恢复演练（恢复到临时库并核对表行数）。

## 4g. 任务队列与 worker（ADR-017，可选，默认关闭）

`TASK_QUEUE_ENABLED=true` 时，RabbitMQ 从"仅日志外送"升级为任务 + 领域
事件总线：`agent-base.tasks`（direct）、`agent-base.events`（topic）、
`agent-base.dlx`、四个任务队列（`tasks.memory_capture` / `tasks.ingest` /
`tasks.scheduler` / `tasks.retention`）、`dlq.*` 与
`retry.<task_type>.<delay>s`（TTL + DLX 回主交换机）。任务类型白名单由
`TASK_QUEUE_TASK_TYPES` 控制；payload 只带引用并脱敏/截断（16 KB 上限）；
入队失败回退进程内执行。

**D1=A 内嵌 worker（默认）**：`TASK_QUEUE_EMBEDDED_WORKER=true` 时 API
进程在 Spring 生命周期内启动内嵌任务消费者，关停时先停 worker 再关闭运行时；
`TASK_QUEUE_ENABLED=false` 时不连 broker、不起线程。

**独立 worker（扩容形态）**：

```bash
java -Dloader.main=io.github.paopaonb666.agentbase.entrypoints.worker.TaskWorkerMain \
  -cp agent-base-memory/target/agent-base-memory-0.6.0-exec.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher --once 10
```

参数：`--once N`（处理满 N 条后退出）、`--queues q1,q2`（只消费指定队列）、
`--help`。worker 使用 `task_idempotency` 消费幂等、单任务超时、TTL 重试/
死信、断线重连与优雅停机。**若运行独立 worker，请显式设
`TASK_QUEUE_EMBEDDED_WORKER=false`**，避免 API 内嵌 worker 与独立 worker
重复消费（幂等表会兜底，但会浪费吞吐）。

**compose**：`docker compose --profile worker up -d --build` 启动 `worker`
服务（与 app 同镜像，`TASK_QUEUE_ENABLED=true`，消费 `tasks.*` 队列）；
默认 `docker compose up` 不启动它。

**可观测**：`/health` 出现 `components["rabbitmq"]`（启用时探活，失败
degraded 但不阻塞请求）；`/metrics` 追加 `task_queue_*` 与
`rabbitmq_queue_ready{queue}` / `rabbitmq_queue_consumers{queue}`（任务队列
+ DLQ）；`GET /v1/ops/status` 返回队列深度、outbox 积压、缓存/锁指标。

**运维要点**：vhost 隔离建议为任务队列与日志外送使用独立 vhost/账号；
积压告警看 `rabbitmq_queue_ready` 与 `/v1/ops/status` 的 `queues.depths`；
DLQ 积压需人工排查后重放（当前无重放 API）；集群 HA 依赖 RabbitMQ 队列
镜像/quorum 配置。

## 4h. 可观测性、安全与运维收口（WP4）

- **健康与指标**：`/health` 在 MySQL 后端下新增 `components["mysql"]`
  （共享池 `SELECT 1`，池缺席回退 checkpointer）；`/metrics` 支持
  `METRICS_TOKEN` Bearer 鉴权（未配置保持开放）；`MemoryMetrics` 使用封闭
  `MEMORY_OPS` 集合；`CacheMetrics`/`LockMetrics` 提供 `snapshot()` 供
  `/v1/ops/status` 使用；慢请求（非 SSE）超过
  `SLOW_REQUEST_THRESHOLD_SECONDS`（默认 1.0s）打 WARNING 日志；
  `MemoryService.healthProbe` 结果缓存 5s。
- **请求链路**：CORS 收紧为方法/请求头白名单；gzip 响应压缩（文本/JSON
  ≥1024 字节，SSE 明确不压缩）；W3C `traceparent` 解析并写入响应
  `X-Trace-ID`、日志 `trace_id/thread_id/user_id` 字段与任务/事件消息
  headers；worker 处理任务时恢复 request/trace 上下文。
- **审计与运维 API**：`GET /threads/{tid}/tool-calls` 与
  `GET /v1/memory/audit` 支持 `offset`/`since`/`until` 分页与时间窗并返回
  `next_offset`（tool-calls 另返回 `total`）；新增只读
  `GET /v1/ops/status`（队列深度、outbox 积压、缓存/锁指标，需身份鉴权）；
  `CoreStore` 新增 `countPendingOutboxEvents`。
- **缓存与安全**：记忆/知识库检索工具增加 30s 进程内结果缓存（容量 512，
  写操作与 `MemoryService.searchCacheVersion()` 变化时失效）；
  `MEMORY_AUTH_SECRET` 支持逗号分隔多密钥轮换（新密钥放首位、旧密钥保留
  至窗口结束）；`scripts/audit_sql_injection.py` 静态审计 Java SQL 拼接；
  上传路由可注入扫描钩子（异常拒绝 400 且不落库）；production 启动检查
  拒绝 MySQL 占位密码 `agent`。
- **最小权限账号**：应用账号只需业务表读写权限；`tool_call_records` /
  `memory_ops` / `memory_versions` 为只追加表，可收紧 UPDATE/DELETE 权限
  （保留期任务需要 DELETE 时单独授权）。
- **密钥轮换**：`MEMORY_AUTH_SECRET=new,old` 平滑轮换；客户端切换新密钥后
  从配置移除旧密钥并重启。
- **依赖健康**：CI 的 `java-dependency-check` 在未配置 `NVD_API_KEY` 时
  跳过；生产发布前应配置 `NVD_API_KEY` 并执行完整依赖审计。
- **降级演练**：停 Redis 验证限流/幂等 fail-open 与锁回退；停 RabbitMQ
  验证 `/health` degraded、任务入队回退进程内、日志外送不阻塞请求；停
  MySQL 验证 `/health` degraded 与就绪探针摘流。

## 5. 容器与 Compose

```bash
cp .env.example .env
# 编辑 .env（LLM_API_KEY、MEMORY_AUTH_SECRET 等）
docker compose up --build
```

`docker-compose.yml` 提供：

- `mysql`：MySQL 8.0（utf8mb4，健康检查，数据卷 `mysql_data`）
- `redis`：Redis 7.4（AOF 持久化，健康检查，数据卷 `redis_data`）
- `logqueue`：RabbitMQ 4.x（`rabbitmq:4-management`，管理界面 15672，数据卷
  `logqueue_data`；日志外送默认关闭，app 只等它"已启动"不等健康检查）
- `app`：本仓库镜像（`Dockerfile`），默认映射 `${APP_PORT:-8000}:8000`，
  容器内通过 `CHECKPOINTER_MYSQL_HOST=mysql`、`REDIS_URL=redis://redis:6379/0`、
  `LOG_QUEUE_URL=amqp://…@logqueue:5672/%2F`、
  `TASK_QUEUE_URL=amqp://…@logqueue:5672/%2F` 覆盖 `.env` 中的本机地址；
  `TASK_QUEUE_EMBEDDED_WORKER` 默认 `true`
- `worker`（`profiles: ["worker"]`）：独立任务 worker，与 app 同镜像，
  `TASK_QUEUE_ENABLED=true`，消费 `tasks.*` 队列；默认不随 `docker compose up`
  启动，启用方式见 §4g

容器内 `/app/data` 为可写数据目录（上传文件等），挂载 `app_data` 卷。

## 6. 健康检查与可观测

- `GET /health`：组件化健康状态（checkpointer / mysql / model / memory /
  redis / log_queue / rabbitmq / scheduler 等）；降级时 HTTP 仍返回 200，
  响应体 `status` 为 `degraded`。
- `GET /metrics`：Prometheus 文本格式指标（请求、工具、LLM、记忆检索、
  缓存/锁/Redis/池/任务队列等；`LOG_QUEUE_ENABLED=true` 时追加
  `log_queue_*`，含 `log_queue_ready` 队列深度）；`METRICS_TOKEN` 非空时
  要求 `Authorization: Bearer <token>`。
- `GET /v1/ops/status`：只读运维状态（队列深度、outbox 积压、缓存/锁
  快照、redis/task_queue 启用状态），需身份鉴权。
- `GET /v1/system/config`：统一鉴权 + 字段级脱敏后的运行配置视图。
- 日志：`LOG_JSON=true` 输出与 Python 版同字段的 JSON 行
  （`ts/level/logger/request_id/trace_id/thread_id/user_id/message`）；
  人类可读行毫秒分隔符差异见 `docs/reference-differences.md`。

## 7. 安全要点

- 用户作用域端点经可插拔 `AuthBackend`；默认 `HmacHeaderAuth` 校验
  `X-User-Sig = HMAC-SHA256(user_id\ntimestamp\nnonce, secret)`，时间戳窗口
  默认 300s，窗口内 nonce 重放返回 401。
- `ENV=production` 且防重放窗口 > 0 时强制携带 `X-User-Nonce`。
- CORS 方法集为显式清单（`GET/POST/PATCH/DELETE/HEAD/OPTIONS`），
  `exposedHeaders` 含 `X-Request-ID` / `X-Trace-ID` / `Retry-After`。
- `MEMORY_AUTH_SECRET` 支持逗号分隔多密钥轮换；production 拒绝 MySQL 占位
  密码 `agent`；上传路由可注入扫描钩子（异常拒绝 400 不落库）。
- 日志、指标、错误信息中不得出现 API key、密码或完整 prompt。
- 漏洞报告请按 [SECURITY.md](../SECURITY.md) 私下提交，不要开公开 issue。

## 8. 端到端验收

```bash
# 1) 启动本地 mock LLM（默认端口 9999）
python scripts/e2e/mock_llm.py 9999

# 2) 启动服务（示例：memory 后端 + 关闭 Redis，便于本地快速验证）
CHECKPOINTER_BACKEND=memory REDIS_ENABLED=false MEMORY_ENABLED=false \
LLM_PROVIDER=openai-compatible LLM_API_KEY=test \
LLM_BASE_URL=http://127.0.0.1:9999/v1 LLM_MODEL=mock \
java -jar agent-base-memory/target/agent-base-memory-0.6.0-exec.jar --server

# 3) 另开终端跑消息树端到端验收
python scripts/e2e/tree_check.py --base-url http://127.0.0.1:8000
```

`scripts/e2e/tree_check.py` 覆盖：首轮对话 → 分岔 → 重新生成 → 分支切换 →
重命名/星标 → 软删子树与恢复 → 导出 MD/JSON → 重启后树/指针存活与续聊。

## 9. 0.6.0 主干一期部署补充（Run 引擎 / 计量 / 发布）

- **版本与迁移**：版本单源 `${revision}=0.6.0`；启动时 `SchemaMigrations`
  以 `GET_LOCK('agent_base_schema_migration',30)` 领跑并应用 0013 `run_engine`、
  0014 `usage_ledger`、0015 `run_inputs`（条件 DDL，无 `IF NOT EXISTS` 语法
  依赖）；校验 `core_schema_versions` 到 `0015`。
- **inline 模式（默认）**：`RUN_EXECUTION_MODE=inline`；`POST /v1/runs`
  异步进程内执行，承诺落库/取消/暂停恢复/原子计量，不承诺崩溃接管。
- **queue 模式**：`RUN_EXECUTION_MODE=queue` + `RUN_QUEUE_URL`（必填）；
  app 与 `agent-base-run-worker` 共用 MySQL/RabbitMQ/Redis；worker 默认
  25s SIGTERM drain，compose `stop_grace_period: 45s`；`/health` 组件
  `run_worker`/`run_outbox`/`run_lease`；`RUN_LIVE_STREAM=redis-stream|off`
  控制逐 token 直播或提交视图降级（详见 ADR-018 与 `docs/releasing.md` §5）。
- **计量**：`USAGE_*` 控制非 run 来源批刷；`/health` `usage` 组件窗口自愈；
  `/v1/runs/{id}/usage`、`/v1/usage` 按签名身份隔离；计量只记不拦（ADR-019）。
- **配置补齐**：`TOOL_*` 韧性/路由/few-shot 与 `LANGSMITH_*` 键由 `Settings`
  解析（`TOOL_*` 运行时能力 Java 侧未迁移，仅配置面收口）；`SEARCH_DDGS_BACKEND`
  为 Python 专属显式忽略并 WARN；env 契约 225 键（`gen_env_catalog.py --check`）。
- **发布与升级顺序**：见 [`docs/releasing.md`](releasing.md)——staging 消费者
  Gate 通过才允许打 tag；0.6.0 与 0.5.0 禁止同时接流量（先停旧 → 迁移 →
  起新 → 回滚反向），Central 制品不可撤回。
- **e2e**：`scripts/e2e/run_e2e.sh` 覆盖消息树、queue 模式 live/off 两档、
  T3 独立 Python Oracle、真 SIGTERM drain（慢 LLM / T20 长工具）与 T1/T15
  真进程接管 fencing（CI `e2e` job 带 MySQL/Redis/RabbitMQ 服务容器）；
  `scripts/e2e/run_docker_compose_stop_e2e.sh` 在 CI `docker` job 验证真
  compose `docker stop`（无 `-t`，按 `stop_grace_period: 45s`）长工具 drain。
