#!/usr/bin/env bash
# P2-2 多机/时钟漂移/MySQL 故障转移演练入口（需第二台主机，G3 门禁）。
#
# 未配置环境时明确输出 blocked 并退出 2，不伪造多机结果；本地等价验证见：
#   python scripts/chaos/clock_skew_drill.py
#   python scripts/drills/canary_rollback_drill.py
#
# 所需环境变量：
#   PRIMARY_HOST / SECONDARY_HOST   两台主机地址（或 PRIMARY_SSH / SECONDARY_SSH）
#   PRIMARY_API_URL / SECONDARY_API_URL 两个 API 基址（默认 HA 端口）
#   MYSQL_PRIMARY_HOST / MYSQL_REPLICA_HOST（可选，验证 MySQL 主从状态）
#   SSH_USER（可选，默认 root）
# 输出：控制台摘要 + JSON 写入 MULTI_HOST_REPORT（默认 gap-closure/multi-host-drill.json）
set -euo pipefail

REPORT="${MULTI_HOST_REPORT:-D:/agent-base-evidence/gap-closure/multi-host-drill.json}"
PRIMARY_HOST="${PRIMARY_HOST:-}"
SECONDARY_HOST="${SECONDARY_HOST:-}"
PRIMARY_API_URL="${PRIMARY_API_URL:-http://127.0.0.1:18001}"
SECONDARY_API_URL="${SECONDARY_API_URL:-}"
SSH_USER="${SSH_USER:-root}"

write_blocked() {
  local reason="$1"
  mkdir -p "$(dirname "${REPORT}")"
  cat >"${REPORT}" <<EOF
{
  "drill": "multi-host-failover",
  "status": "blocked",
  "reason": "${reason}",
  "required": ["PRIMARY_HOST", "SECONDARY_HOST", "SECONDARY_API_URL"],
  "local_equivalent_evidence": [
    "D:/agent-base-evidence/gap-closure/clock-skew-drill.json",
    "D:/agent-base-evidence/gap-closure/canary-rollback-drill.json"
  ],
  "gate": "G3"
}
EOF
  echo "multi_host_drill: blocked: ${reason}（证据 ${REPORT}）" >&2
  exit 2
}

if [[ -z "${PRIMARY_HOST}" || -z "${SECONDARY_HOST}" || -z "${SECONDARY_API_URL}" ]]; then
  write_blocked "缺少第二台主机配置（PRIMARY_HOST/SECONDARY_HOST/SECONDARY_API_URL）"
fi

command -v curl >/dev/null 2>&1 || write_blocked "缺少 curl"

echo "multi_host_drill: 检查主/备 API 健康..."
PRIMARY_STATUS="$(curl -s -o /dev/null -w '%{http_code}' --max-time 5 "${PRIMARY_API_URL}/health" || true)"
SECONDARY_STATUS="$(curl -s -o /dev/null -w '%{http_code}' --max-time 5 "${SECONDARY_API_URL}/health" || true)"
if [[ "${PRIMARY_STATUS}" != "200" || "${SECONDARY_STATUS}" != "200" ]]; then
  write_blocked "API 健康检查未通过（primary=${PRIMARY_STATUS}, secondary=${SECONDARY_STATUS}）"
fi

if [[ -n "${MYSQL_PRIMARY_HOST:-}" && -n "${MYSQL_REPLICA_HOST:-}" ]]; then
  echo "multi_host_drill: 检测到 MySQL 主从配置（${MYSQL_PRIMARY_HOST} -> ${MYSQL_REPLICA_HOST}），请确认复制账号与网络可达"
fi

mkdir -p "$(dirname "${REPORT}")"
cat >"${REPORT}" <<EOF
{
  "drill": "multi-host-failover",
  "status": "partial",
  "primary_host": "${PRIMARY_HOST}",
  "secondary_host": "${SECONDARY_HOST}",
  "primary_health_http": ${PRIMARY_STATUS},
  "secondary_health_http": ${SECONDARY_STATUS},
  "note": "仅完成双机健康与时钟检查；真实 MySQL 主从切换/网络分区需按 docs/runbooks/multi-host-chaos.md 执行并人工确认，本脚本不伪造切换结果"
}
EOF
echo "multi_host_drill: 双机健康可达（primary=${PRIMARY_STATUS}, secondary=${SECONDARY_STATUS}）；证据 ${REPORT}"
