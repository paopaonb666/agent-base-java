# 生产上线 Runbook（Go/No-Go 与灰度回滚）

## 1. 上线前检查（Go/No-Go）

- [ ] `ENV=production`，`AUTH_MODE` 显式配置（`hmac`/`api_key`/`jwt`）；`api_key` 至少一个非空 `AUTH_API_KEYS`，`jwt` 配置 `AUTH_JWT_SECRET` 或合法 `AUTH_JWT_JWKS_URL`。
- [ ] `LLM_API_KEY`、`MEMORY_AUTH_SECRET`（`MEMORY_ENABLED=true` 时）、`RATE_LIMIT_PER_MINUTE>=1`、`CHECKPOINTER_MYSQL_PASSWORD`、`LOG_QUEUE_PASSWORD` 均为真实值（非占位值）；`CORS_ORIGINS` 不含 `*`。
- [ ] 启用 `python_repl` 时 `SANDBOX_PROVIDER=process|docker`（推荐 `docker`）；`noop` 会拒绝 EXEC 并在 production 启动 fail-fast。
- [ ] 数据库迁移 checksum 无漂移；升级前已执行 `scripts/backup_mysql.sh`（建议 `BACKUP_PITR=1` + 加密 + 校验和），并验证 `restore_drill_result.json` / `pitr_drill_result.json` 达标。
- [ ] HA 栈（`docker-compose.ha.yml`）`/health` 为 `status=ok` 且 `run_workers` 无 stale；监控栈 Prometheus/Alertmanager/webhook receiver 健康，`promtool test rules` 通过。
- [ ] 24h soak 完成且 `soak_24h_result.json` 的 `completed=true`，可用性/成功率/p95/内存/连接池曲线满足 SLO。
- [ ] CI 全绿：`java`、`contracts`、`sbom-osv`、`e2e`、`docker`、`security-scan`（Trivy OS CVE 0 HIGH/CRITICAL、fs secret/misconfig clean、Semgrep p/java clean）。
- [ ] 前端 `pnpm test` / `typecheck` / `build` / `test:e2e` 通过；`ui` 镜像构建与 smoke 通过。

## 2. 发布与灰度

1. 构建并标记不可变镜像：`agent-base-java:<REV>`、`agent-base-ui:<REV>`；记录镜像 digest 与 `docker build`/Trivy 报告。
2. 灰度实例：在独立端口/临时容器以生产等价 env 启动新镜像，验证 `/health`、`/v1/agents/chat/invoke`（mock 或小流量）、`/v1/runs`、前端 `ui` 页面与 SSE。
3. 切流：HA 栈逐台替换 `api1`/`api2`/`worker1`/`worker2`（保持至少 1 API + 1 worker 在线），观察 `/health`、5xx、延迟、outbox 积压与告警。
4. 全量：确认无异常后替换剩余实例；保留旧镜像用于回滚。

## 3. 回滚

- 代码/镜像回滚：将 Compose 镜像 tag 切回上一稳定版本并 `docker compose -f docker-compose.ha.yml up -d`（或回滚部署编排），保留数据库兼容（迁移只做加法，禁止直接回退已应用迁移）。
- 配置回滚：恢复上一版 `.env`/Compose 配置后重启受影响实例；确认 `AUTH_MODE`/`SANDBOX_PROVIDER` 等 fail-fast 校验通过。
- 数据回滚：仅在新版本造成数据损坏且确认无法前向修复时，使用 `scripts/backup_mysql.sh` 备份 + `scripts/restore_drill.sh` 恢复；需要精确时间点用 `scripts/pitr_drill.sh` 流程（MySQL 8 `mysqlbinlog`）。
- 回滚后验证：`/health` 全部 ok、关键读接口与 SSE 正常、告警恢复通知到达、审计链 `AuditService.verify` 通过。

## 4. 值班交接

- 告警 Runbook：`docs/runbooks/alerting.md`；迁移 Runbook：`docs/runbooks/migrations.md`。
- 监控：Prometheus 19090、Alertmanager 19093、webhook receiver 19095；SLO 与燃烧率规则见 `monitoring/alerts.yml` 与 `monitoring/slo.md`。
