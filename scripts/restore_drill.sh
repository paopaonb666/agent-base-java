#!/usr/bin/env bash
# 备份 → 临时库恢复 → 版本/表/核心数据校验 演练脚本，自动计时并输出 RTO/RPO JSON。
#
# 用法：
#   MYSQL_HOST=127.0.0.1 MYSQL_PORT=3306 MYSQL_USER=root MYSQL_PASSWORD=... \
#   MYSQL_DATABASE=agent_base RESTORE_REPORT=/tmp/restore_report.json \
#     scripts/restore_drill.sh
#
#   # 直接使用已有备份（支持 .sql.gz / .sql.gz.enc）
#   BACKUP_FILE=/backups/agent_base-....sql.gz RESTORE_REPORT=... scripts/restore_drill.sh
#
# 环境变量：
#   MYSQL_HOST/MYSQL_PORT/MYSQL_USER/MYSQL_PASSWORD/SOURCE_DB/MYSQL_DATABASE
#   RESTORE_DB（默认唯一临时库名）、KEEP_RESTORE_DB=1 保留恢复库
#   BACKUP_FILE（可选；未设置时调用 scripts/backup_mysql.sh 现做一份）
#   BACKUP_ENCRYPTION_KEY_FILE（加密备份解密）
#   MYSQL_CLIENT_CONTAINER（可选；docker exec 在 MySQL 容器内执行客户端）
#   RESTORE_REPORT（可选；JSON 报告路径）
set -euo pipefail

CLIENT_CONTAINER="${MYSQL_CLIENT_CONTAINER:-}"
MYSQL_HOST="${MYSQL_HOST:-127.0.0.1}"
MYSQL_PORT="${MYSQL_PORT:-3306}"
MYSQL_USER="${MYSQL_USER:-root}"
MYSQL_PASSWORD="${MYSQL_PASSWORD:-}"
SOURCE_DB="${SOURCE_DB:-${MYSQL_DATABASE:-agent_base}}"
MYSQL_DATABASE="${MYSQL_DATABASE:-${SOURCE_DB}}"
RESTORE_DB="${RESTORE_DB:-agent_base_restore_drill_$(date +%s)}"
KEEP_RESTORE_DB="${KEEP_RESTORE_DB:-0}"
BACKUP_FILE="${BACKUP_FILE:-}"
BACKUP_ENCRYPTION_KEY_FILE="${BACKUP_ENCRYPTION_KEY_FILE:-}"
RESTORE_REPORT="${RESTORE_REPORT:-}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

if [[ -z "${MYSQL_PASSWORD}" ]]; then
  echo "restore_drill.sh: MYSQL_PASSWORD 不能为空" >&2
  exit 1
fi
for ident in "${SOURCE_DB}" "${RESTORE_DB}"; do
  if [[ ! "${ident}" =~ ^[A-Za-z0-9_]+$ ]]; then
    echo "restore_drill.sh: 非法数据库名: ${ident}" >&2
    exit 1
  fi
done
if [[ "${RESTORE_DB}" == "${SOURCE_DB}" ]]; then
  echo "restore_drill.sh: RESTORE_DB 不能等于 SOURCE_DB" >&2
  exit 1
fi

json_escape() {
  printf '%s' "$1" | sed 's/\\/\\\\/g; s/"/\\"/g'
}

mysql_option_quote() {
  local value="$1"
  value="${value//\\/\\\\}"
  value="${value//\"/\\\"}"
  value="${value//$'\n'/\\n}"
  value="${value//$'\r'/\\r}"
  value="${value//$'\t'/\\t}"
  printf -v "$2" '"%s"' "${value}"
}

CNF=""
TMP_BACKUP_DIR=""
if [[ -z "${CLIENT_CONTAINER}" ]]; then
  mysql_option_quote "${MYSQL_HOST}" HOST_OPT
  mysql_option_quote "${MYSQL_PORT}" PORT_OPT
  mysql_option_quote "${MYSQL_USER}" USER_OPT
  mysql_option_quote "${MYSQL_PASSWORD}" PASSWORD_OPT
  WORK_WIN="$(pwd -W 2>/dev/null || pwd)"
  CNF="$(mktemp "${WORK_WIN}/.agent-base-cnf.XXXXXX")"
  {
    printf '[client]\n'
    printf 'host=%s\n' "${HOST_OPT}"
    printf 'port=%s\n' "${PORT_OPT}"
    printf 'user=%s\n' "${USER_OPT}"
    printf 'password=%s\n' "${PASSWORD_OPT}"
  } >"${CNF}"
else
  if ! command -v docker >/dev/null 2>&1; then
    echo "restore_drill.sh: MYSQL_CLIENT_CONTAINER 需要 docker" >&2
    exit 1
  fi
fi
trap 'rm -f "${CNF:+${CNF}}"; if [[ -n "${TMP_BACKUP_DIR}" ]]; then rm -rf "${TMP_BACKUP_DIR}"; fi' EXIT

run_mysql() {
  if [[ -n "${CLIENT_CONTAINER}" ]]; then
    docker exec -i -e MYSQL_PWD="${MYSQL_PASSWORD}" "${CLIENT_CONTAINER}" \
      mysql -h127.0.0.1 -P3306 -u"${MYSQL_USER}" "$@"
  else
    mysql --defaults-extra-file="${CNF}" "$@"
  fi
}

STARTED_AT="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
STARTED_EPOCH="$(date +%s)"
DUMP_SECONDS=0

if [[ -z "${BACKUP_FILE}" ]]; then
  TMP_BACKUP_DIR="$(mktemp -d)"
  DUMP_START="$(date +%s)"
  OUT_LINE="$(MYSQL_CLIENT_CONTAINER="${CLIENT_CONTAINER}" MYSQL_HOST="${MYSQL_HOST}" \
    MYSQL_PORT="${MYSQL_PORT}" MYSQL_USER="${MYSQL_USER}" MYSQL_PASSWORD="${MYSQL_PASSWORD}" \
    MYSQL_DATABASE="${SOURCE_DB}" BACKUP_DIR="${TMP_BACKUP_DIR}" BACKUP_KEEP_DAYS=0 \
    BACKUP_PITR=0 BACKUP_ENCRYPTION_KEY_FILE="${BACKUP_ENCRYPTION_KEY_FILE}" \
    "${SCRIPT_DIR}/backup_mysql.sh" | grep '^backup written: ' | tail -1)"
  BACKUP_FILE="${OUT_LINE#backup written: }"
  DUMP_SECONDS=$(( $(date +%s) - DUMP_START ))
fi
if [[ -z "${BACKUP_FILE}" || ! -f "${BACKUP_FILE}" ]]; then
  echo "restore_drill.sh: 备份文件不存在: ${BACKUP_FILE}" >&2
  exit 1
fi
if [[ -f "${BACKUP_FILE}.sha256" ]]; then
  EXPECTED="$(awk '{print $1}' "${BACKUP_FILE}.sha256")"
  ACTUAL="$(sha256sum "${BACKUP_FILE}" | awk '{print $1}')"
  if [[ "${EXPECTED}" != "${ACTUAL}" ]]; then
    echo "restore_drill.sh: 备份 sha256 校验失败" >&2
    exit 1
  fi
fi
BACKUP_SIZE="$(wc -c <"${BACKUP_FILE}" | tr -d ' ')"
BACKUP_MTIME="$(stat -c %Y "${BACKUP_FILE}")"
BACKUP_AGE=$(( $(date +%s) - BACKUP_MTIME ))
if [[ "${BACKUP_AGE}" -lt 0 ]]; then BACKUP_AGE=0; fi

RESTORE_START="$(date +%s)"
run_mysql -e "DROP DATABASE IF EXISTS ${RESTORE_DB}; CREATE DATABASE ${RESTORE_DB} CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;"
DECRYPT_TMP=""
cleanup_decrypt() { if [[ -n "${DECRYPT_TMP}" ]]; then rm -f "${DECRYPT_TMP}"; fi; }
trap 'cleanup_decrypt; rm -f "${CNF:+${CNF}}"; if [[ -n "${TMP_BACKUP_DIR}" ]]; then rm -rf "${TMP_BACKUP_DIR}"; fi' EXIT
if [[ "${BACKUP_FILE}" == *.enc ]]; then
  if [[ -z "${BACKUP_ENCRYPTION_KEY_FILE}" || ! -f "${BACKUP_ENCRYPTION_KEY_FILE}" ]]; then
    echo "restore_drill.sh: 加密备份需要 BACKUP_ENCRYPTION_KEY_FILE" >&2
    exit 1
  fi
  BACKUP_WIN_DIR="$(cd "$(dirname "${BACKUP_FILE}")" && (pwd -W 2>/dev/null || pwd))"
  DECRYPT_TMP="$(mktemp "${BACKUP_WIN_DIR}/.decrypt.XXXXXX")"
  openssl enc -d -aes-256-cbc -pbkdf2 -iter 200000 \
    -pass "file:${BACKUP_ENCRYPTION_KEY_FILE}" -in "${BACKUP_FILE}" -out "${DECRYPT_TMP}"
  gzip -dc "${DECRYPT_TMP}" | run_mysql "${RESTORE_DB}"
elif [[ "${BACKUP_FILE}" == *.gz ]]; then
  gzip -dc "${BACKUP_FILE}" | run_mysql "${RESTORE_DB}"
else
  run_mysql "${RESTORE_DB}" <"${BACKUP_FILE}"
fi
RESTORE_LOADED="$(date +%s)"
RESTORE_SECONDS=$(( RESTORE_LOADED - RESTORE_START ))

VERIFY_START="$(date +%s)"
SOURCE_TABLES="$(run_mysql -N -B -e "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='${SOURCE_DB}'")"
RESTORED_TABLES="$(run_mysql -N -B -e "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='${RESTORE_DB}'")"
CORE_TABLES=(core_schema_versions thread_index runs run_events usage_records memories audit_events tool_call_records)
SOURCE_JSON="{"
RESTORED_JSON="{"
MATCH="true"
first=1
for table in "${CORE_TABLES[@]}"; do
  src_count="$(run_mysql -N -B -e "SELECT COUNT(*) FROM ${SOURCE_DB}.${table}" 2>/dev/null || echo "missing")"
  dst_count="$(run_mysql -N -B -e "SELECT COUNT(*) FROM ${RESTORE_DB}.${table}" 2>/dev/null || echo "missing")"
  if [[ "${src_count}" != "${dst_count}" ]]; then MATCH="false"; fi
  if [[ "${first}" -eq 0 ]]; then SOURCE_JSON+=", "; RESTORED_JSON+=", "; fi
  first=0
  SOURCE_JSON+="\"${table}\": \"${src_count}\""
  RESTORED_JSON+="\"${table}\": \"${dst_count}\""
done
SOURCE_JSON+="}"
RESTORED_JSON+="}"
if [[ "${SOURCE_TABLES}" != "${RESTORED_TABLES}" ]]; then MATCH="false"; fi
VERIFY_SECONDS=$(( $(date +%s) - VERIFY_START ))
RTO_SECONDS=$(( $(date +%s) - RESTORE_START ))
FINISHED_AT="$(date -u +%Y-%m-%dT%H:%M:%SZ)"

if [[ "${KEEP_RESTORE_DB}" != "1" ]]; then
  run_mysql -e "DROP DATABASE IF EXISTS ${RESTORE_DB};"
fi

REPORT_TMP=""
if [[ -n "${RESTORE_REPORT}" ]]; then
  mkdir -p "$(dirname "${RESTORE_REPORT}")"
  REPORT_TMP="${RESTORE_REPORT}.tmp"
  BACKUP_JSON="$(json_escape "${BACKUP_FILE}")"
  cat >"${REPORT_TMP}" <<EOF
{
  "started_at": "${STARTED_AT}",
  "finished_at": "${FINISHED_AT}",
  "source_db": "${SOURCE_DB}",
  "restore_db": "${RESTORE_DB}",
  "backup_file": "${BACKUP_JSON}",
  "backup_size_bytes": ${BACKUP_SIZE},
  "backup_age_seconds": ${BACKUP_AGE},
  "dump_seconds": ${DUMP_SECONDS},
  "restore_seconds": ${RESTORE_SECONDS},
  "verify_seconds": ${VERIFY_SECONDS},
  "rto_seconds": ${RTO_SECONDS},
  "source_tables": ${SOURCE_TABLES},
  "restored_tables": ${RESTORED_TABLES},
  "source_counts": ${SOURCE_JSON},
  "restored_counts": ${RESTORED_JSON},
  "match": ${MATCH},
  "kept_restore_db": $([[ "${KEEP_RESTORE_DB}" == "1" ]] && echo true || echo false)
}
EOF
  mv -f "${REPORT_TMP}" "${RESTORE_REPORT}"
  REPORT_TMP=""
fi

echo "restore drill ok: database=${RESTORE_DB} tables=${RESTORED_TABLES} dump_seconds=${DUMP_SECONDS} restore_seconds=${RESTORE_SECONDS} rto_seconds=${RTO_SECONDS} match=${MATCH} backup=${BACKUP_FILE}"
if [[ -n "${RESTORE_REPORT}" ]]; then
  echo "restore report: ${RESTORE_REPORT}"
fi
if [[ "${MATCH}" != "true" ]]; then
  echo "restore_drill.sh: 恢复后表/核心数据不一致" >&2
  exit 1
fi
