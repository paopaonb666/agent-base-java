# Agent-base 监控与告警栈

面向 `docker-compose.ha.yml` 的可复现监控栈：Prometheus 抓取两个 API 的
`/metrics`，Alertmanager 做分组/抑制/路由，webhook receiver 落盘并可选转发
到真实 IM/Webhook 渠道。

## 启动

```bash
# 1) 先启动 HA 栈（网络名固定为 agent-base-ha_default）
docker compose -f docker-compose.ha.yml up -d --build

# 2) 启动监控栈
docker compose -f monitoring/docker-compose.monitoring.yml up -d

# 3) 可选：转发到真实渠道（Slack/飞书/钉钉/通用 Webhook）
ALERT_FORWARD_WEBHOOK_URL="https://example.invalid/webhook" \
ALERT_FORWARD_FORMAT=slack \
docker compose -f monitoring/docker-compose.monitoring.yml up -d
```

- Prometheus: http://127.0.0.1:19090
- Alertmanager: http://127.0.0.1:19093
- Webhook receiver: http://127.0.0.1:19095/health、/notifications
- 通知落盘：`alert_data` 卷内 `/data/alerts.jsonl`；也可用
  `docker compose -p agent-base-monitoring exec webhook-receiver cat /data/alerts.jsonl` 查看。

端口可用 `PROMETHEUS_PORT`、`ALERTMANAGER_PORT`、`ALERT_WEBHOOK_PORT` 覆盖。
若 HA API 端口不是默认 18001/18002，请同步修改 `monitoring/prometheus.yml`
里的 targets，或直接使用容器网络地址 `api1:8000`/`api2:8000`（当前默认）。

## 规则

`monitoring/alerts.yml` 包含：

- 可用性：`AgentBaseTargetDown`、`AgentBaseAvailabilityBurnFast`（5m+1h，
  14.4x 燃烧率）、`AgentBaseAvailabilityBurnSlow`（6h+3d，1x）。
- API 错误预算（99.9% SLO，0.1% 预算）：`AgentBaseHigh5xxRate`、
  `AgentBaseErrorBudgetBurnFast`（5m+1h，14.4x）、
  `AgentBaseErrorBudgetBurnMedium`（30m+6h，6x）、
  `AgentBaseErrorBudgetBurnSlow`（6h+3d，1x）。
- 编排/模型：`AgentBaseOutboxBacklog`、`AgentBaseOutboxDead`、
  `AgentBaseP95LatencyHigh`、`AgentBaseCircuitOpen`。

多窗口燃烧率规则遵循 Google SRE Workbook 的 2% / 5% / 慢燃烧思路：短窗口
确认正在燃烧，长窗口避免瞬时抖动误报。规则文件不依赖外部模板，可直接
`promtool check rules monitoring/alerts.yml` 校验。

## 通知渠道

默认 receiver 为本地 webhook（`http://webhook-receiver:9095/alerts`），
接收后写入 JSONL 并可通过 `ALERT_FORWARD_WEBHOOK_URL` + 
`ALERT_FORWARD_FORMAT=raw|slack|feishu|dingtalk|text` 转发到真实渠道。
未配置转发地址时，接收器仍是一个真实可达的 HTTP 通知端点，可用于验证
Alertmanager 的分组、抑制、firing/resolved 通知链路。

## 仪表盘与 Runbook

- Grafana 仪表盘：`monitoring/dashboards/agent-base-overview.json`（导入 Grafana，
  datasource 选择 Prometheus）。
- 告警处置手册：`docs/runbooks/alerting.md`。
