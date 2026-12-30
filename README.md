# agent-base-java

<!-- version:0.6.0 -->

> **规范源声明**：本仓库是 `agent-base` 的**规范源（canonical implementation）**。Python 仓 `paopaonb666/agent-base` 已冻结为**对照实现**——仅接受安全修复与阻断性缺陷修复，新契约、新行为、新表只在本仓库先落。冻结口径见 [`docs/freeze-policy.md`](docs/freeze-policy.md)；0.6.0 主干一期（W0–W6）计划与记录见 [`docs/plans/2026-12-29-mainline-phase1/`](docs/plans/2026-12-29-mainline-phase1/README.md)。

`agent-base` 的 Java 21 / Spring Boot 4 实现：LangGraph 语义迷你图运行时 +
模块注册表 + 配置契约 + FastAPI 等价服务入口 + 持久化 Run 引擎 + 记忆子系统。
0.6.0 起对外提供与 Python 0.5.0 兼容的 HTTP/SSE/业务表契约，同时新增 **Run
实体、持久化执行、队列 worker、原子计量与严格契约门禁**（ADR-018/019）。

## 模块结构

```
.
├── pom.xml                 # 父 POM（<revision>0.6.0 版本单源、Central 元数据、JaCoCo/PIT）
├── mvn-settings.xml        # 项目级 Maven 设置（阿里云 https 镜像）
├── Dockerfile              # 多阶段构建（ARG REVISION、通配 jar、版本 label）
├── docker-compose.yml      # MySQL + Redis + RabbitMQ + app + run-worker（profile）
├── contracts/              # OpenAPI / SSE 事件 schema / env 契约 + 门禁脚本
├── scripts/
│   ├── contracts/          # env catalog 生成/校验、6 连变异脚本
│   ├── release/            # staging 消费者 Gate、OSV 门
│   └── e2e/                # 消息树、run 协议 live/off、SIGTERM drain e2e
├── agent-base/             # 基座（core / extensions / toolkit / modules / entrypoints）
└── agent-base-memory/      # 记忆子系统独立发行包（ServiceLoader 插件）
```

## 构建与测试

需 JDK 21 与 Maven 3.9+：

```bash
mvn -s mvn-settings.xml verify    # 测试 + JaCoCo + failsafe VersionInfoIT + PIT(core.run≥60)
mvn -s mvn-settings.xml package   # 产出 exec jar 与 CycloneDX SBOM（target/bom.json）
```

`verify` 门禁：

- JUnit 5 单元测试 + 真 MySQL 8 集成测试（`Mysql*IntegrationTest`，需
  `CHECKPOINTER_MYSQL_*`；CI `java` job 提供服务容器并设 `REQUIRE_MYSQL_IT=true`，
  本地不可用时按 skip，CI/强制模式下失败）；
- JaCoCo：全局 LINE ≥ 0.80；新类显式 includes（`core/run/**`、`RunsRoutes`、
  `RunEventStream`、`RunLiveBridge`、`RunWorkerMain`、`extensions/runqueue/**`、
  `EnvKeyCatalog`）LINE ≥ 0.85 / BRANCH ≥ 0.75；
- PIT 变异门：仅 `core.run` 包，`MUTATION_SCORE ≥ 60`（`-Dpit.skip=true` 可临时跳过）；
- failsafe `VersionInfoIT`：以 `Version.VERSION`（由 pom `<revision>` 过滤）为
  期望，校验 JAR manifest / `version.properties` / `java -cp jar Version`
  一致且无未展开占位符。

其他 CI job（`.github/workflows/ci.yml`）：`contracts`（env 单源校验 + 契约测试 +
6 连变异全红）、`release-dry-run`（staging 消费者 Gate）、`sbom-osv`
（CycloneDX SBOM + osv-scanner，HIGH/CRITICAL 非 0）、`e2e`（真 MySQL/Redis/
RabbitMQ 全套）、`docker`（镜像构建 + 版本 label 校验）、`java-dependency-check`
（OWASP dependency-check 需 `NVD_API_KEY`，未配置时跳过）。**注意**：`mvn verify`
本身不包含依赖审计与 OSV 扫描，它们是独立 CI job。

产物：

- `agent-base/target/agent-base-0.6.0-exec.jar` —— 基座（不含记忆包；`/v1/memory` 为 404）
- `agent-base-memory/target/agent-base-memory-0.6.0-exec.jar` —— 基座 + 记忆包完整部署形态
- 普通 jar / `-sources.jar` / `-javadoc.jar` 由 `-Prelease` 产出；staging Gate
  校验两模块 flattened POM 无 `${...}` 残留、父 POM 无 `${project.version}`/`${revision}` 残留后消费者可从本地仓库解析。

## 运行

读取与 Python 版相同的 `.env`（配置契约 225 键，`contracts/env.contract.json`
与 `EnvKeyCatalog` 单源；`python scripts/contracts/gen_env_catalog.py --check` 校验）：

```bash
# CLI（单轮 / 交互式 / 恢复会话 / 版本）
java -jar agent-base/target/agent-base-0.6.0-exec.jar --message "你好"
java -jar agent-base/target/agent-base-0.6.0-exec.jar --module chat --thread-id <id>
java -jar agent-base/target/agent-base-0.6.0-exec.jar --version

# SSE 服务（默认 8000 端口；inline 模式默认）
java -jar agent-base-memory/target/agent-base-memory-0.6.0-exec.jar --server

# queue 模式独立 worker（compose profile run-worker 同款）
java -Dloader.main=io.github.paopaonb666.agentbase.entrypoints.worker.RunWorkerMain \
  -cp agent-base-memory/target/agent-base-memory-0.6.0-exec.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher

# 日志外送 / 异步任务 worker（ADR-015 / ADR-017）
java -Dloader.main=io.github.paopaonb666.agentbase.entrypoints.logconsumer.LogConsumerMain \
  -cp agent-base-memory/target/agent-base-memory-0.6.0-exec.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher --out ./logs
```

### 执行模式（ADR-018）

- **inline（默认）**：`RUN_EXECUTION_MODE=inline`；`POST /v1/runs` 创建 queued
  run 后由 app 进程内 `RunInlineDispatcher` 异步 claim 执行；承诺落库/取消/
  暂停恢复/原子计量，**不承诺崩溃接管**（单进程内联没有第二执行者）。
- **queue**：`RUN_EXECUTION_MODE=queue` + 必填 `RUN_QUEUE_URL`（缺失启动
  fail-fast）；outbox（`RunDispatch` 两阶段 relay）→ 独立 RabbitMQ 队列
  `RUN_QUEUE_NAME` → `agent-base-run-worker`（consumer + relay + maintenance
  三合一）；支持租约过期接管（`RUN_AUTO_TAKEOVER`）、SIGTERM drain（让出
  `attempt-1` + 新 `dispatch_seq`，`stop_grace_period: 45s`）、Finalizer 补跑。
- **SSE 流式**：`/v1/runs/{id}/events` 为提交视图（帧带 `id: seq`，`after_seq`/
  `Last-Event-ID` 重连，裁剪水位返回 410 `events_expired`）；queue 模式
  `RUN_LIVE_STREAM=redis-stream` 时 worker 经 Redis Stream `run:{id}:live`
  逐 token 直播（at-most-once、不重放），`off` 或 Redis 不可用时诚实降级
  提交视图（**queue 模式下 invoke 实时流为节点粒度，逐 token 直播需 Redis
  Stream 或改回 inline**）。

### 主要端点（0.6.0）

- Run 协议：`POST /v1/runs`、`GET /v1/runs`（keyset 游标）、`GET /v1/runs/{id}`、
  `GET /v1/runs/{id}/events`、`POST /v1/runs/{id}/{cancel,steer,resume,retry}`、
  `GET /v1/runs/{id}/usage`、`GET /v1/usage`（均签名身份隔离，非属主 404 掩蔽）。
- 旧 thread 路由委托：四处 `LastRun` 改查 `runs`；旧 `/threads/{tid}/steer`
  优先委托 occupying run；旧 `/continue` 对非终态线程 409 指引 resume、非
  miner 模块 409 `run_conflict`；线程删除走墓碑单事务（取消 occupying run +
  删状态，迟到提交被拒）。
- 其余对话/记忆/运维端点与 0.5.0 兼容；契约见 `contracts/openapi.yaml` 与
  `contracts/events.schema.json`（9 种 SSE 事件类型，`done`/`error` 带 `run_id`）。

### 配置要点

- `USAGE_*`（W5）：`USAGE_ENABLED=true`、`USAGE_FLUSH_INTERVAL_MS=1000`、
  `USAGE_BATCH_SIZE=200`、`USAGE_QUEUE_CAPACITY=4096`、`USAGE_WINDOW_SECONDS=60`；
  非 run 来源（memory_capture/compaction）批量记账；`/health` 增 `usage` 组件
  （窗口内丢弃/失败或刷盘停滞 degraded，窗口滑过自愈），`/metrics` 导出
  `usage_recorder_*`。
- `RUN_*`：执行模式、队列、租约/心跳、重试/配额、SSE 配额与裁剪、保留期等
  （见 `.env.example` 与 `docs/deployment.md`）。
- `TOOL_*` 韧性/路由/few-shot 与 `LANGSMITH_*` 键在 0.6.0 起由 `Settings`
  显式解析（此前 Java 侧静默忽略）；`TOOL_*` 对应 Python ADR-009/010/011 的
  运行时能力在 Java 侧仍未实现（仅配置面收口）；`SEARCH_DDGS_BACKEND` 为
  Python 专属、Java 侧显式忽略并 WARN。

## 质量与契约门

- `contracts/openapi.yaml` 反射路由双向覆盖 + 核心资源递归严格 schema
  （`OpenApiStrictLintTest`）+ 真端口 SSE 字节校验；`contracts/events.schema.json`
  9 类型；`contracts/env.contract.json` 225 键含 `sampleValue`/`consumedBySettings`，
  `EnvKeyCatalogParameterizedTest` 逐键驱动 `Settings.load` 断言变化（单值枚举
  断言非法值被点名拒绝，`SEARCH_DDGS_BACKEND` 断言显式忽略）。
- 契约变异脚本 6 连全红：`drop-openapi-path` / `add-unregistered-endpoint` /
  `event-type-flip` / `event-required-drop` / `env-add-key` /
  `openapi-core-schema-unstrict`。
- 发布与依赖门：`docs/releasing.md`（staging 消费者 Gate、tag workflow、
  OSV 门、部署顺序与回滚）；OSV 扫描两模块 compile/runtime 依赖，HIGH/CRITICAL
  阻断；CycloneDX 2.9.1 生成 `target/bom.json`。当前依赖基线为 Spring Boot
  4.2.1 / Spring Framework 7.1.1 / Tomcat 11.0.30 / Netty 4.2.22 / Lettuce
  7.8.0 / amqp-client 5.37.1 / Jackson 3.1.9 + 2.21.9 / OpenNLP 2.5.14 /
  protobuf-java 3.25.9（OSV 零 HIGH/CRITICAL）。

## 与 Python 版的已知差异

完整登记簿（有意差异 / 规范面 / 待修清零）见
[`docs/reference-differences.md`](docs/reference-differences.md)。要点：

| 差异 | 说明 |
| --- | --- |
| 执行引擎 | 新增 `runs`/`run_events`/`run_steers`/`run_inputs`/`usage_records`/`user_run_guards`/`thread_deletions`（迁移 0013–0015）与持久化执行/队列 worker/计量；Python 0.5.0 无 Run 实体，0.6.0 与 0.5.0 禁止同时接流量（升级顺序见 `docs/releasing.md` §4） |
| 线程独占 | occupying run 存在时同线程新 invoke 409；旧 `/continue` 非 miner 409 指引 `/v1/runs/{id}/resume`（行为变化） |
| queue 模式流式 | `RUN_LIVE_STREAM=redis-stream` 逐 token 直播；`off`/Redis 不可用降级为提交视图（节点粒度） |
| 计量 | 只记不拦（ADR-019）：逐候选 `usage_records`、finish 同事务原子落库、非 run 来源 `UsageRecorder` 批刷 |
| 对话状态存储 | Java 自有 `ab_thread_states` JSON 快照表（checkpointer memory/mysql；`sqlite` 已移除）；业务表 DDL 与 Python 版兼容 |
| 未迁移项 | python_repl、DuckDuckGo 引擎（启用即显式报错/忽略）；`TOOL_*` 韧性/路由/few-shot 运行时未迁移（仅配置解析） |
| 发布 | 版本单源 `${revision}=0.6.0` → `version.properties` → `Version.java`（缺失/`${` 抛错）；staging 消费者 Gate 通过才允许打 tag；Central 制品不可撤回 |

其余差异（日志格式、422 文案语言、score 舍入层级、supervisor 派生线程键等）
见差异登记簿。

## 端到端验收（`scripts/e2e/`）

```bash
# 全套（CI e2e job：真 MySQL 8 + Redis 7 + RabbitMQ 3；本地无中间件时可跳过对应段）
python -m pip install httpx fastapi uvicorn pymysql
bash scripts/e2e/run_e2e.sh
E2E_SKIP_QUEUE=1 bash scripts/e2e/run_e2e.sh   # 仅消息树 e2e
```

- `scripts/e2e/mock_llm.py` / `scripts/e2e/mock_llm_stdlib.py`：OpenAI 兼容 mock
  LLM（stdlib 版支持 `slow` 在途、`slowtool`/`toolfast`/`tool` 工具调用与
  `role=tool` 后续文本，用于 T3/T15/T20）。
- `scripts/e2e/mock_mcp_slow.py`：零依赖 MCP stdio mock（`sleep` 工具 +
  start/end 计数文件），供长工具/僵尸 fencing 用例。
- `scripts/e2e/tree_check.py`：消息树完整流程（分岔/重新生成/切换/删除恢复/导出/重启持久化）。
- `scripts/e2e/run_protocol_e2e.py`：`POST /v1/runs` → `/events` SSE → 详情/用量/
  跨用户 404；支持 `--tier live|off`。
- `scripts/e2e/run_t3_oracle_e2e.py`：T3 独立 Python 抓流 Oracle（off 双实例断线
  重连 + `after_seq` 优先冲突 + live 归一 + 直读 MySQL `run_events` 比对）。
- `scripts/e2e/run_queue_sigterm_e2e.py`：慢 LLM worker1 在途 → 真 SIGTERM →
  drain 让出 queued（attempt-1）→ worker2 续跑 succeeded（attempt 净不变）。
- `scripts/e2e/run_long_tool_drain_e2e.py`：T20 真长工具（MCP `slow_sleep`）在途
  SIGTERM → 工具协作中止（starts=2/ends=1）→ worker2 从 cursor.next 续跑成功。
- `scripts/e2e/run_fencing_e2e.py`：T1 真 `kill -9` 接管 + T15 真 `SIGSTOP`
  僵尸（工具前冻结）→ 接管 → `SIGCONT` 零迟到写入 + 外部工具计数仅 B 一次。
- `scripts/e2e/run_docker_compose_stop_e2e.sh`：T20 真 compose `docker stop`
  （无 `-t`，按 `stop_grace_period: 45s`）长工具 drain + 重启 worker 续跑
  （CI `docker` job 执行）。
- `scripts/e2e/run_e2e.sh`：串联以上全部 6 段（消息树 + 两档 live + T3 Oracle +
  慢 LLM drain + 长工具 drain + 真进程接管 fencing）。
- `scripts/e2e/e2e_mock_server.py`：确定性 SSE mock 服务（前端联调用）。

## 文档

- [`docs/adr/018-run-entity-and-durable-execution.md`](docs/adr/018-run-entity-and-durable-execution.md)：Run 实体与持久化执行（at-least-once/延迟/混跑升级/流式降级）
- [`docs/adr/019-usage-record-only.md`](docs/adr/019-usage-record-only.md)：计量只记不拦
- [`docs/releasing.md`](docs/releasing.md)：版本单源、staging Gate、tag workflow、发布与部署顺序
- [`docs/deployment.md`](docs/deployment.md)：部署与配置说明
- [`docs/reference-differences.md`](docs/reference-differences.md)：规范源 vs 对照实现差异登记簿（待修已清零）
- [`docs/freeze-policy.md`](docs/freeze-policy.md)：Python 冻结口径
- [`docs/adr/004-java-mini-graph-engine.md`](docs/adr/004-java-mini-graph-engine.md)、[`docs/adr/007-inprocess-scheduler.md`](docs/adr/007-inprocess-scheduler.md)、[`docs/adr/017-rabbitmq-task-queue.md`](docs/adr/017-rabbitmq-task-queue.md)
- [`CHANGELOG.md`](CHANGELOG.md)：版本变更记录（0.6.0 迁移说明）
