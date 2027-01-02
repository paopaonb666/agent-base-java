# 运维演练与生产配置补充 Runbook（gap-closure）

本手册补充 P0 阶段新增的本地演练脚本与生产配置项；不修改既有报告。
所有演练使用一次性数据库/临时目录/临时容器，不触碰 `agent_base` 生产库与
`agent-base-ha` 栈；证据统一写入 `D:/agent-base-evidence/gap-closure/`（脱敏，
不含密钥/真实内容）。

## 1. 真 MySQL 演练（P0-3）

前置：本地 MySQL 8 可用（`CHECKPOINTER_MYSQL_HOST=127.0.0.1`、
`CHECKPOINTER_MYSQL_PORT=13306`，账号从 `.env` 读取，不打印），并设置
`REQUIRE_MYSQL_IT=true`。

```bash
# 记忆生命周期破坏性演练（一次性库 agent_base_drill）
DRILL_MYSQL_DATABASE=agent_base_drill \
DRILL_EVIDENCE_OUT=D:/agent-base-evidence/gap-closure/mysql-memory-drill.json \
CHECKPOINTER_MYSQL_HOST=127.0.0.1 CHECKPOINTER_MYSQL_PORT=13306 \
CHECKPOINTER_MYSQL_USER=<user> CHECKPOINTER_MYSQL_PASSWORD=<password> \
REQUIRE_MYSQL_IT=true \
  mvn -o -B -Djacoco.skip=true -Dpit.skip=true \
  -Dtest=MemoryLifecycleMysqlIntegrationTest \
  -DfailIfNoTests=false -Dsurefire.failIfNoSpecifiedTests=false test

# schema 迁移故障/漂移演练（一次性库 agent_base_drill_mig）
DRILL_MIGRATION_DATABASE=agent_base_drill_mig \
DRILL_MIGRATION_EVIDENCE_OUT=D:/agent-base-evidence/gap-closure/mysql-migration-drill.json \
CHECKPOINTER_MYSQL_HOST=127.0.0.1 CHECKPOINTER_MYSQL_PORT=13306 \
CHECKPOINTER_MYSQL_USER=<user> CHECKPOINTER_MYSQL_PASSWORD=<password> \
REQUIRE_MYSQL_IT=true \
  mvn -o -B -Djacoco.skip=true -Dpit.skip=true \
  -Dtest=MysqlMigrationDrillIntegrationTest \
  -DfailIfNoTests=false -Dsurefire.failIfNoSpecifiedTests=false test
```

覆盖：多租户隔离/敏感内容拒绝/向量列/版本回滚/线程清理/保留期清理/隐私擦除
（动作 A）；核心迁移全量应用、checksum 漂移 fail-fast 与恢复、自定义迁移失败
不记版本且无半成品表、版本表备份恢复后重试只补未应用迁移（动作 B）。

## 2. 工具生态真实联调（P0-4）

```bash
# SearXNG：启动一次性 searxng/searxng 容器（临时端口 18888 + json 格式）并跑 IT
python scripts/drills/searxng_live.py \
  --evidence D:/agent-base-evidence/gap-closure/searxng-live.json

# MCP：确定性本地 stdio server（scripts/drills/mcp_stdio_server.py）真实握手/调用/崩溃重连
python scripts/drills/mcp_live.py \
  --evidence D:/agent-base-evidence/gap-closure/mcp-live.json

# DuckDuckGo：真实 html.duckduckgo.com 探测（限流/验证码/网络阻断如实记录）
python scripts/drills/duckduckgo_live.py \
  --evidence D:/agent-base-evidence/gap-closure/duckduckgo-live.json
```

配置项：`SEARCH_ENGINE_PRIORITY`（`tavily,searxng,duckduckgo` 子集）、
`SEARXNG_BASE_URL`、`SEARXNG_API_KEY`（可选 Bearer）、`MCP_ENABLED=true` +
`MCP_SERVERS_JSON`（stdio/streamable_http/sse）。演练不改生产 `.env`。

## 3. 模型供应商与预算 429（P0-5）

Anthropic / Gemini 已纳入 `Settings.KNOWN_PROVIDERS`，使用原生 SSE 流式
（Messages / `:streamGenerateContent?alt=sse`）：

```dotenv
LLM_PROVIDER=anthropic   # 或 gemini
LLM_BASE_URL=https://api.anthropic.com   # 可省略（内置默认）；自建网关时显式配置
LLM_API_KEY=<key>
LLM_MODEL=<model>
```

`LLM_FALLBACKS`、熔断与 tool-safe 回退语义保持不变；未配置 key 的供应商在
真实矩阵中标注 skipped，不伪造结果。真实最小 live smoke（只记录 provider/
model/status/latency/usage，不含 key 与内容）：

```bash
python scripts/drills/provider_live_smoke.py \
  --out D:/agent-base-evidence/gap-closure/provider-live-smoke.json
```

本机 `.env` 已配置 DeepSeek（`LLM_PROVIDER=deepseek`）时验证 `/models` 与
1-token `/chat/completions`；Anthropic/Gemini 缺 `ANTHROPIC_API_KEY`/
`GEMINI_API_KEY` 时如实标注 skipped（G2 门禁）。

### 模型探活降噪配置（P1-6）

`/health` 的 `model` 探活新增三个可选环境键（默认值完全兼容现有监控）：

- `HEALTH_PROBE_MODEL_TIMEOUT_MS=3000`：连接/读取超时毫秒（100..60000）；
- `HEALTH_PROBE_MODEL_RETRIES=0`：网络异常后的重试次数（0..5）；
- `HEALTH_PROBE_MODEL_SOFT=false`：true 时 `components.model` 以及外部
  embedding 端点不可达导致的 `components.memory=degraded` 仍如实报告，
  但不再把整体 `/health` status 拖成 `degraded`（本地存储 `memory=error`
  仍会降级，核心组件 readiness 与外部依赖分离）。

生产建议：保留默认 `SOFT=false` 以兼容现有告警，先调大超时/重试（如
`HEALTH_PROBE_MODEL_TIMEOUT_MS=5000`、`HEALTH_PROBE_MODEL_RETRIES=1`）；
若监控希望把外部模型故障交给 `AgentBaseCircuitOpen` 等专用告警而不是
`AgentBaseTargetDown`/可用性降级，可显式设 `HEALTH_PROBE_MODEL_SOFT=true`。
定向测试证据：`D:/agent-base-evidence/gap-closure/p1-health-probe-tests.log`。

预算 429 全链路 E2E（真实路由 + 本地 OpenAI-compatible stub）：

```bash
mvn -o -B -Djacoco.skip=true -Dpit.skip=true \
  -Dtest=Budget429HttpTest -DfailIfNoTests=false \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

关键配置：`BUDGET_ENFORCEMENT=enforce`、`BUDGET_DEFAULT_LIMIT_USD`（极小值触发
429）、`LLM_PRICING_JSON={"*":{"input":1,"output":2}}`、
`LLM_OUTPUT_RESERVE_TOKENS=4096`。预期：HTTP 429 + `code=budget_exceeded`、
provider stub 零调用、usage ledger 无新增、审计 `budget.exceeded` 含
`"stage":"preflight"`。

## 4. 安全扫描与 DAST（P0-7）

```bash
# Secret 扫描覆盖（合成 Java 假密钥验证 + 工作树/git 历史；脱敏报告）
python scripts/drills/secret_scan_drill.py \
  --out D:/agent-base-evidence/gap-closure/gitleaks-report.json

# Java 依赖漏洞扫描（OSV API，无 NVD key 也可执行）
python scripts/drills/dependency_vuln_scan.py \
  --deps-file D:/agent-base-evidence/maven-deps.txt \
  --out D:/agent-base-evidence/gap-closure/dependency-vuln-report.json

# 最终镜像重建 + Trivy 全量扫描（OS + Java library）+ CycloneDX SBOM + OSV
python scripts/drills/final_image_scan.py

# 本地 DAST：ZAP baseline（镜像可用时）；等价 HTTP 越权/泄漏检查
python scripts/drills/zap_baseline.py --target http://host.docker.internal:18001
python scripts/drills/authz_dast.py --base-url http://127.0.0.1:18001 \
  --out D:/agent-base-evidence/gap-closure/authz-dast.json
```

CI：`.github/workflows/ci.yml` 新增 `secret-scan` job（gitleaks 工作树 + 历史）；
`java-dependency-check` 在 `NVD_API_KEY` 未配置时自动改跑 OSV-Scanner 依赖门，
不再静默跳过。

## 5. 备份 / PITR / 告警 / 可观测（P0-8）

```bash
# PITR 工具链检查（mysql:8.0 镜像 mysqlbinlog/mysqldump/mysql + compose binlog 配置）
python scripts/drills/pitr_tooling_check.py \
  --out D:/agent-base-evidence/gap-closure/pitr-tooling-check.txt

# 备份生命周期演练（加密/校验/异地/密钥轮换/保留清理/解密恢复；一次性库）
python scripts/drills/backup_lifecycle_drill.py \
  --out D:/agent-base-evidence/gap-closure/backup-lifecycle-drill.json

# 告警邮件本地闭环（Alertmanager 临时容器 → 本地 SMTP 捕获）
python scripts/drills/alert_email_drill.py \
  --out D:/agent-base-evidence/gap-closure/alert-email-drill.json

# Prometheus 保留/持久化检查（只读）
python scripts/drills/prometheus_retention_check.py \
  --out D:/agent-base-evidence/gap-closure/prometheus-retention-check.json
```

PITR 说明（实测修正）：官方 `mysql:8.0`（Oracle Linux minimal）镜像**不包含**
`mysqlbinlog`（仅含 `mysql`/`mysqldump`/`mysqladmin` 等），不能直接用于 binlog
重放。`scripts/pitr_drill.sh` 的 preflight 按以下顺序选择可用来源：

1. `MYSQL_CLIENT_CONTAINER` 容器自带 `mysqlbinlog`（例如服务端改用
   `mysql:8.0-debian` 或自定义镜像安装了 mysql-client）；
2. 宿主机 MySQL 8 的 `mysqlbinlog`（`mysqlbinlog --no-defaults --version`
   需为 Ver 8.x；本机 `D:/mysql/bin` 的 5.7 客户端会被拒绝）；
3. `MYSQL_BINLOG_CLIENT_IMAGE=mysql:8.0-debian`（需本地已有镜像）：
   preflight 通过后，脚本用 `docker cp` 把 binlog 文件复制到临时目录，再以
   临时挂载 `-v <tmp>:/binlog:ro` 在客户端镜像中执行 `mysqlbinlog` 并管道
   回放到恢复库。

本机实测：`mysql:8.0` 服务端 + `mysql:8.0-debian` 客户端镜像回退通过。
一次性容器真实演练（不触碰 HA/生产库）：

```bash
python scripts/drills/pitr_drill_run.py \
  --evidence D:/agent-base-evidence/gap-closure/pitr-drill.json \
  --report D:/agent-base-evidence/gap-closure/pitr-drill-report.json
```

生产备份建议：`BACKUP_PITR=1` + `BACKUP_ENCRYPTION_KEY_FILE` +
`BACKUP_OFFSITE_DIR` + `BACKUP_KEEP_DAYS`；`scripts/backup_mysql.sh --verify`
会校验 sha256、解密/gzip 与核心表 DDL。密钥轮换时旧备份仍用旧密钥解密，
新备份使用新密钥（演练脚本覆盖该语义）。

Prometheus 保留检查当前配置为 15d 本地卷保留、`unless-stopped`、healthcheck
与 Alertmanager 已接线；缺口为无 remote_write/长期 TSDB、无日志聚合/OTel
追踪、Prometheus 卷无独立备份演练（均为 P2 平台决策，不伪造已完成）。

生产告警渠道：见 `docs/runbooks/alerting.md` 的「生产 SMTP/IM 配置与验收」。

## 6. 前端补齐与真实后端 E2E（P0-6）

```bash
cd D:/agent-base-ui
pnpm test && pnpm typecheck && pnpm build && pnpm test:e2e
# UI Docker 镜像
docker build -t agent-base-ui:verify .
```

Playwright 配置默认在测试 dev server 启用 `NEXT_PUBLIC_ENABLE_MESSAGE_TREE=1`
以覆盖消息树面板；生产构建默认仍关闭（`.env.example` 说明）。新增
`test/e2e/flows.spec.ts` 覆盖上传/预览、审批批准/拒绝继续、steer/停止、回放
分叉、消息树分支切换/取消归档/恢复、错误重试、知识库加载/空态/上传/撤销/
记忆停用删除/画像等 mocked 流程。

## 7. 灰度回滚与多机/时钟漂移（P1-4 / P2-2）

```bash
# 灰度权重 10→50→100、被动健康回退、版本回滚流量（只读 HA /health）
python scripts/drills/canary_rollback_drill.py \\
  --out D:/agent-base-evidence/gap-closure/canary-rollback-drill.json

# 时钟漂移本地等价（容器/宿主 epoch 偏移 + HMAC 窗口内/外时间戳）
python scripts/chaos/clock_skew_drill.py \\
  --out D:/agent-base-evidence/gap-closure/clock-skew-drill.json

# 多机演练入口（缺第二台主机时输出 blocked，不伪造；需 G3）
bash scripts/chaos/multi_host_drill.sh
```

多机/网络分区/MySQL 故障转移步骤见 `docs/runbooks/multi-host-chaos.md`；
未配置第二台主机时保持 `gap-closure/multi-host-drill.json` 为 `blocked`。
