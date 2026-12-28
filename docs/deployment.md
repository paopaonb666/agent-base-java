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
| Compose | `docker compose up --build` | MySQL 8.0 + Redis 7.4 + app（读取 `.env`） |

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

## 5. 容器与 Compose

```bash
cp .env.example .env
# 编辑 .env（LLM_API_KEY、MEMORY_AUTH_SECRET 等）
docker compose up --build
```

`docker-compose.yml` 提供：

- `mysql`：MySQL 8.0（utf8mb4，健康检查，数据卷 `mysql_data`）
- `redis`：Redis 7.4（AOF 持久化，健康检查，数据卷 `redis_data`）
- `app`：本仓库镜像（`Dockerfile`），默认映射 `${APP_PORT:-8000}:8000`，
  容器内通过 `CHECKPOINTER_MYSQL_HOST=mysql`、`REDIS_URL=redis://redis:6379/0`
  覆盖 `.env` 中的本机地址

容器内 `/app/data` 为可写数据目录（上传文件等），挂载 `app_data` 卷。

## 6. 健康检查与可观测

- `GET /health`：组件化健康状态（checkpointer / model / memory / redis 等）；
  降级时 HTTP 仍返回 200，响应体 `status` 为 `degraded`。
- `GET /metrics`：Prometheus 文本格式指标（请求、工具、LLM、记忆检索等）。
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
