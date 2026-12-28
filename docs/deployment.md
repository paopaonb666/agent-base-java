# 部署与配置

本仓库是 `agent-base` 的 Java 21 / Spring Boot 3 实现。对外配置契约与
Python 版保持一致（同一份 `.env` 键名与语义），业务表 DDL 逐条对齐，可与
Python 版共用同一个 MySQL 库（对话状态快照表 `ab_thread_states` 由 Java 侧
自行管理）。

## 1. 运行形态

| 形态 | 入口 | 说明 |
| --- | --- | --- |
| CLI | `java -jar agent-base/target/agent-base-0.3.0-exec.jar --message "你好"` | 单轮 / 交互式 / 恢复会话（`--module`、`--thread-id`、`--version`） |
| SSE 服务 | `java -jar agent-base-memory/target/agent-base-memory-0.3.0-exec.jar --server` | 默认 8000 端口；完整部署形态（基座 + 记忆包） |
| 容器 | `docker build -t agent-base-java .` | 多阶段构建，非 root（uid/gid 10001），HEALTHCHECK `/health` |
| Compose | `docker compose up --build` | MySQL 8.0 + Redis 7.4 + RabbitMQ（`logqueue`，可选）+ app（读取 `.env`） |

> 只装基座（`agent-base-0.3.0-exec.jar`）时 `/v1/memory` 返回 404，对应
> Python「只装基座」语义；日常部署使用 `agent-base-memory` 的 exec jar。

## 2. 前置依赖

- **JDK 21**（编译与运行；`pom.xml` 的 `maven.compiler.release=21`，enforcer
  要求 Java ≥ 21、Maven ≥ 3.8）。
- **Maven 3.9+**（项目级 `mvn-settings.xml` 提供阿里云 https 镜像与本地仓库
  配置；不修改用户全局 `~/.m2/settings.xml`）。
- **MySQL 8.0**（生产持久化推荐；`CHECKPOINTER_BACKEND=mysql` 时必需）。
- **Redis 7.4**（默认开启，承载 nonce 防重放、分布式锁、SSE 镜像等治理状态；
  `REDIS_ENABLED=false` 时回退进程内实现，单进程行为不变）。
- **RabbitMQ 4.x**（可选，仅日志外送队列 ADR-015 使用；`LOG_QUEUE_ENABLED=false`
  默认关闭时不连接、不起线程、不挂 appender）。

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
     -cp agent-base-memory/target/agent-base-memory-0.3.0-exec.jar \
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
  `LOG_QUEUE_URL=amqp://…@logqueue:5672/%2F` 覆盖 `.env` 中的本机地址

容器内 `/app/data` 为可写数据目录（上传文件等），挂载 `app_data` 卷。

## 6. 健康检查与可观测

- `GET /health`：组件化健康状态（checkpointer / model / memory / redis /
  log_queue 等）；降级时 HTTP 仍返回 200，响应体 `status` 为 `degraded`。
- `GET /metrics`：Prometheus 文本格式指标（请求、工具、LLM、记忆检索等；
  `LOG_QUEUE_ENABLED=true` 时追加 `log_queue_*`，含 `log_queue_ready` 队列深度）。
- `GET /v1/system/config`：统一鉴权 + 字段级脱敏后的运行配置视图。
- 日志：`LOG_JSON=true` 输出与 Python 版同字段的 JSON 行
  （`ts/level/logger/request_id/message`）；人类可读行毫秒分隔符差异见
  `docs/java-differences.md`。

## 7. 安全要点

- 用户作用域端点经可插拔 `AuthBackend`；默认 `HmacHeaderAuth` 校验
  `X-User-Sig = HMAC-SHA256(user_id\ntimestamp\nnonce, secret)`，时间戳窗口
  默认 300s，窗口内 nonce 重放返回 401。
- `ENV=production` 且防重放窗口 > 0 时强制携带 `X-User-Nonce`。
- CORS 方法集为显式清单（`GET/POST/PATCH/DELETE/HEAD/OPTIONS`），
  `exposedHeaders` 含 `X-Request-ID` / `Retry-After`。
- 日志、指标、错误信息中不得出现 API key、密码或完整 prompt。
- 漏洞报告请按 [SECURITY.md](../SECURITY.md) 私下提交，不要开公开 issue。

## 8. 端到端验收

```bash
# 1) 启动本地 mock LLM（默认端口 9999）
python scripts/mock_llm.py 9999

# 2) 启动服务（示例：memory 后端 + 关闭 Redis，便于本地快速验证）
CHECKPOINTER_BACKEND=memory REDIS_ENABLED=false MEMORY_ENABLED=false \
LLM_PROVIDER=openai-compatible LLM_API_KEY=test \
LLM_BASE_URL=http://127.0.0.1:9999/v1 LLM_MODEL=mock \
java -jar agent-base-memory/target/agent-base-memory-0.3.0-exec.jar --server

# 3) 另开终端跑消息树端到端验收
python scripts/e2e_tree_check.py --base-url http://127.0.0.1:8000
```

`scripts/e2e_tree_check.py` 覆盖：首轮对话 → 分岔 → 重新生成 → 分支切换 →
重命名/星标 → 软删子树与恢复 → 导出 MD/JSON → 重启后树/指针存活与续聊。
