# Agent-base 告警 Runbook

本手册对应 `monitoring/alerts.yml` 中的告警规则，面向值班/值守人员。
监控栈启动方式与通知渠道配置见 `monitoring/README.md`。

## 通用排查顺序

1. 看 `/health`（两个 API 都看）：`status` 是否 `degraded`，重点组件
   `mysql`、`redis`、`run_worker`、`run_outbox`、`run_lease`、`run_workers`。
2. 看 `/v1/ops/status`：`workers` 中 running/stale/stopped 分布；确认是否有
   心跳超时的陈旧 worker（维护任务会自动标 stopped，`/health` 的
   `run_workers` 只把活跃实例计入 running）。
3. 看 Prometheus `/alerts` 与 Alertmanager UI（19093）：确认告警实例、开始时间、
   是否已有 resolved。
4. 看 webhook receiver 的 `/notifications` 或 `alert_data` 卷内
   `/data/alerts.jsonl`，确认通知确实到达。
5. 看容器状态与日志：
   ```bash
   docker compose -p agent-base-ha -f docker-compose.ha.yml ps
   docker compose -p agent-base-ha -f docker-compose.ha.yml logs --tail=200 api1 worker1
   ```

## AgentBaseTargetDown

- 含义：Prometheus 连续 10s 抓不到某个 API 的 `/metrics`。
- 处置：确认容器/进程是否退出、端口是否被占用、`/metrics` 是否因
  `METRICS_TOKEN` 返回 401（配置 token 时 Prometheus 需带鉴权）。重启故障
  实例：`docker compose -p agent-base-ha -f docker-compose.ha.yml start api1`；
  若持续崩溃看启动日志中的配置快速失败信息。
- 恢复验证：Prometheus target 回到 up；Alertmanager 收到 resolved 通知。

## AgentBaseAvailabilityBurnFast / AgentBaseAvailabilityBurnSlow

- 含义：99.9% 可用性 SLO 的错误预算燃烧率超过 14.4x（5m+1h，快烧）或
  1x（6h+3d，慢烧）。快烧约 1 小时耗尽 2% 月度预算。
- 处置：优先恢复服务（重启故障 API/恢复基础设施），再看根因；慢烧安排
  排查计划，检查频繁重启、依赖抖动或部署回滚。
- 验证：`avg_over_time(up{job="agent-base-api"}[5m])` 回到 1，燃烧率回落到阈值下。

## AgentBaseHigh5xxRate

- 含义：1 分钟窗口 5xx 比例 > 1%。
- 处置：查 API 日志与 `http_requests_total` 按 route/status 分解；常见原因：
  MySQL/Redis/RabbitMQ 不可达、LLM provider 故障、配置错误。必要时降级/
  回滚到上一镜像；确认依赖健康后重启 API。
- 验证：5xx 比例回落，Alertmanager resolved。

## AgentBaseErrorBudgetBurnFast / Medium / Slow

- 含义：API 5xx 错误预算（0.1%）多窗口燃烧率告警。
  - Fast：5m+1h > 14.4x，critical，立即处理。
  - Medium：30m+6h > 6x，warning，当天处理。
  - Slow：6h+3d > 1x，warning，排期治理。
- 处置：同 `AgentBaseHigh5xxRate`；同时检查是否由同一根因触发多条告警
  （Alertmanager 按 alertname/service/instance 分组，TargetDown 会抑制同实例
  的 warning/critical）。
- 验证：燃烧率回落到阈值下，错误预算消耗停止。

## AgentBaseP95LatencyHigh

- 含义：非 `/health` 请求 5 分钟 p95 > 5s。
- 处置：查 LLM provider 延迟/限流、MySQL 慢查询、工具调用超时、线程池/
  信号量排队。必要时降低并发或切换 fallback 模型；确认恢复后 p95 回落。

## AgentBaseOutboxBacklog

- 含义：`run_outbox_pending > 10` 持续 20s。
- 处置：确认 worker 存活（`/v1/ops/status`）、RabbitMQ 健康、relay 日志；
  RabbitMQ 重启后 consumer 会按指数退避重连，观察 `run_outbox_pending` 是否
  下降。必要时重启 worker 或排查队列阻塞。
- 验证：pending 回落到 0，`run_outbox_oldest_pending_seconds` 回到安全范围。

## AgentBaseOutboxDead

- 含义：`run_outbox_dead_total > 0`，outbox 出现死信。
- 处置：查死信原因（消息格式/路由/权限/队列声明冲突），修复后清理/重放
  死信；保留现场日志。禁止直接清表掩盖问题。

## AgentBaseCircuitOpen

- 含义：LLM 熔断器打开（`llm_circuit_open_current > 0`）。
- 处置：确认上游 LLM provider 状态、网络、API key 配额；熔断冷却后
  half-open 会探测恢复；必要时切换 `LLM_FALLBACKS` 或备用 provider。

## 值班与升级

- critical：立即通知值班，15 分钟内响应；30 分钟未恢复升级到 owner。
- warning：工作时间内响应，4 小时内给出处置/排期。
- 通知渠道：默认 webhook receiver 落盘；生产需设置
  `ALERT_FORWARD_WEBHOOK_URL` 接到企业 IM/值班平台，并保留 resolved 通知。
- 变更后验证：每次发布/回滚后确认 Prometheus targets up、规则无 firing、
  webhook 收到测试通知（可在 Alertmanager 触发测试告警或临时停一个 API 演练）。

## 模型探活降级噪声治理（P1-6）

24h soak 期间曾出现 `components.model` 因外部模型端点 3s 连接超时短暂变为
`error:net:HttpConnectTimeoutException`，导致整体 `/health` `degraded`
（随后自愈）。这是**外部模型依赖**抖动，不是核心存储/worker 故障。可用以下
环境键调优（默认值兼容现有监控与告警）：

| 键 | 默认 | 范围 | 说明 |
| --- | --- | --- | --- |
| `HEALTH_PROBE_MODEL_TIMEOUT_MS` | 3000 | 100..60000 | 探活连接/读取超时毫秒 |
| `HEALTH_PROBE_MODEL_RETRIES` | 0 | 0..5 | 网络异常后的立即重试次数 |
| `HEALTH_PROBE_MODEL_SOFT` | false | bool | true 时 `model` 与外部 embedding 导致的 `memory=degraded` 仍出现在 components，但不拖垮整体 status；本地存储 `memory=error` 仍会降级 |

处置建议：

- 看到 `model` 单独异常时，先看 `/health` 的 `checkpointer/mysql/redis/
  run_worker/run_outbox/run_lease` 是否均为 `ok`；若只有 `model` 异常且
  API 请求正常，优先按外部供应商故障处理（查 `AgentBaseCircuitOpen`、
  provider 状态/网络/配额）。
- 生产若希望把外部模型状态与核心 readiness 分离，可设
  `HEALTH_PROBE_MODEL_SOFT=true`（仍保留 `components.model` 明细与
  `AgentBaseCircuitOpen` 告警）；未设置前行为与历史完全一致。
- 调整后通过 `/health` 观察 `components.model` 是否仍如实报告失败，不要用
  关闭 `HEALTH_PROBE_MODEL` 的方式掩盖故障（关闭后只校验配置格式）。

## 生产 SMTP/IM 配置与验收（P0-8 / P1-5）

默认监控栈使用本地 webhook receiver 落盘（`/data/alerts.jsonl`），不依赖外部
凭据。生产需按以下任一方式接入真实渠道；凭据只放部署环境变量或挂载的
secret 文件，不写入仓库与 `.env.example`。

### 邮件（Alertmanager email receiver）

在 `monitoring/alertmanager.yml` 的生产副本（或临时挂载配置）中配置全局
SMTP 与 email receiver，示例字段：

```yaml
global:
  resolve_timeout: 5m
  smtp_smarthost: '<smtp-host>:587'
  smtp_from: '<alertmanager@example.com>'
  smtp_auth_username: '<user>'
  smtp_auth_password_file: '/run/secrets/alertmanager_smtp_password'
  smtp_require_tls: true

route:
  receiver: email-oncall
  group_by: ['alertname', 'service', 'instance']
  group_wait: 10s
  group_interval: 30s
  repeat_interval: 4h

receivers:
  - name: email-oncall
    email_configs:
      - to: '<oncall@example.com>'
        send_resolved: true
```

生产验收步骤（本地等价演练见 `scripts/drills/alert_email_drill.py`）：

1. 用临时配置启动 Alertmanager（不覆盖现有监控栈配置），确认
   `GET /-/ready` 返回 200。
2. 通过 `POST /api/v2/alerts` 注入一条 `alertname=AgentBaseDrillEmail`、
   `severity=critical` 的测试告警。
3. 确认值班邮箱收到主题/正文含 `AgentBaseDrillEmail` 的邮件，随后恢复
   （`endsAt` 或停止告警）确认收到 resolved 通知（`send_resolved: true`）。
4. 记录证据（主题、收发件人、延迟、计数；不含密码）到
   `D:/agent-base-evidence/gap-closure/alert-email-drill.json` 或生产验收记录。

### IM / Webhook

- 复用 `monitoring/docker-compose.monitoring.yml` 的 `ALERT_FORWARD_WEBHOOK_URL`
  + `ALERT_FORWARD_FORMAT=slack|feishu|dingtalk|text|raw` 转发到企业 IM 机器人；
  webhook 凭据通过部署环境变量注入，不写入仓库。
- 验收：触发测试告警确认 IM 收到 firing 与 resolved 通知；确认 Alertmanager
  分组/抑制（`AgentBaseTargetDown` 抑制同实例 warning/critical）符合预期。

### 本地演练与生产门禁

- 本地闭环（无外部凭据）：
  `python scripts/drills/alert_email_drill.py --out D:/agent-base-evidence/gap-closure/alert-email-drill.json`
- 真实 SMTP/IM 渠道验收属于 G5 门禁（需用户提供测试/生产凭据与收件人）；
  未提供前只在报告中标注本地演练通过、生产渠道待配置，不伪造真实发送结果。
