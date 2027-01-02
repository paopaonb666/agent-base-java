#!/usr/bin/env bash
# MySQL 时间点恢复（PITR）演练：备份 → 增量变更 → 模拟误操作 → 恢复基线 +
# 重放 binlog 到误操作之前 → 校验增量在、误操作不在，并输出计时 JSON。
#
# 前提：MySQL 8 已开启 binlog（docker-compose.ha.yml 默认 --log-bin=mysql-bin
# --binlog-format=ROW），且执行账号具备 RELOAD/REPLICATION CLIENT 权限。
# 建议在 staging/演练库执行；脚本会临时创建/删除 pitr_probe 表。
#
# 用法：
#   MYSQL_CLIENT_CONTAINER=agent-base-ha-mysql-1 MYSQL_USER=root MYSQL_PASSWORD=... \
#   PITR_SOURCE_DB=agent_base_pitr PITR_REPORT=/tmp/pitr_report.json \
#     scripts/pitr_drill.sh
#
# 环境变量：
#   MYSQL_HOST/MYSQL_PORT/MYSQL_USER/MYSQL_PASSWORD/MYSQL_CLIENT_CONTAINER
#   MYSQL_BINLOG_CLIENT_IMAGE（可选；当客户端/服务端容器缺少 mysqlbinlog 时，
#     使用带 mysqlbinlog 的镜像（如 mysql:8.0-debian）通过 docker cp + 临时挂载重放）
#   PITR_SOURCE_DB（默认 agent_base_pitr）、PITR_RESTORE_DB（默认唯一临时库名）
#   PITR_BACKUP_DIR（默认临时目录；KEEP_PITR_BACKUP=1 保留）
#   BACKUP_ENCRYPTION_KEY_FILE（可选；备份加密并解密恢复）
#   PITR_REPORT（JSON 报告路径）
#   MYSQL_BINLOG_DIR（host 模式下的 binlog 目录；容器模式自动从 @@log_bin_basename 推导）
set -euo pipefail

CLIENT_CONTAINER="${MYSQL_CLIENT_CONTAINER:-}"
MYSQL_BINLOG_CLIENT_IMAGE="${MYSQL_BINLOG_CLIENT_IMAGE:-}"
BINLOG_MODE=""
BINLOG_TMP_DIR=""
WORK_WIN="$(pwd -W 2>/dev/null || pwd)"
MYSQL_HOST="${MYSQL_HOST:-127.0.0.1}"
MYSQL_PORT="${MYSQL_PORT:-3306}"
MYSQL_USER="${MYSQL_USER:-root}"
MYSQL_PASSWORD="${MYSQL_PASSWORD:-}"
SOURCE_DB="${PITR_SOURCE_DB:-agent_base_pitr}"
RESTORE_DB="${PITR_RESTORE_DB:-agent_base_pitr_restore_$(date +%s)}"
BACKUP_ENCRYPTION_KEY_FILE="${BACKUP_ENCRYPTION_KEY_FILE:-}"
PITR_REPORT="${PITR_REPORT:-}"
KEEP_PITR_BACKUP="${KEEP_PITR_BACKUP:-0}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

if [[ -z "${MYSQL_PASSWORD}" ]]; then
  echo "pitr_drill.sh: MYSQL_PASSWORD 不能为空" >&2
  exit 1
fi
for ident in "${SOURCE_DB}" "${RESTORE_DB}"; do
  if [[ ! "${ident}" =~ ^[A-Za-z0-9_]+$ ]]; then
    echo "pitr_drill.sh: 非法数据库名: ${ident}" >&2
    exit 1
  fi
done
if [[ "${RESTORE_DB}" == "${SOURCE_DB}" ]]; then
  echo "pitr_drill.sh: PITR_RESTORE_DB 不能等于 PITR_SOURCE_DB" >&2
  exit 1
fi

json_escape() { printf '%s' "$1" | sed 's/\\/\\\\/g; s/"/\\"/g'; }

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
DECRYPT_TMP=""
if [[ -z "${CLIENT_CONTAINER}" ]]; then
  mysql_option_quote "${MYSQL_HOST}" HOST_OPT
  mysql_option_quote "${MYSQL_PORT}" PORT_OPT
  mysql_option_quote "${MYSQL_USER}" USER_OPT
  mysql_option_quote "${MYSQL_PASSWORD}" PASSWORD_OPT
  CNF="$(mktemp "${WORK_WIN}/.agent-base-pitr-cnf.XXXXXX")"
  {
    printf '[client]\n'
    printf 'host=%s\n' "${HOST_OPT}"
    printf 'port=%s\n' "${PORT_OPT}"
    printf 'user=%s\n' "${USER_OPT}"
    printf 'password=%s\n' "${PASSWORD_OPT}"
  } >"${CNF}"
fi
cleanup() {
  if [[ -n "${RESTORE_DB}" ]]; then
    run_mysql -e "DROP DATABASE IF EXISTS ${RESTORE_DB};" >/dev/null 2>&1 || true
  fi
  run_mysql "${SOURCE_DB}" -e "DROP TABLE IF EXISTS pitr_probe;" >/dev/null 2>&1 || true
  rm -f "${CNF:+${CNF}}" "${DECRYPT_TMP:+${DECRYPT_TMP}}"
  if [[ -n "${BINLOG_TMP_DIR}" ]]; then
    rm -rf "${BINLOG_TMP_DIR}"
  fi
  if [[ "${KEEP_PITR_BACKUP}" != "1" && -n "${TMP_BACKUP_DIR}" ]]; then
    rm -rf "${TMP_BACKUP_DIR}"
  fi
}
trap cleanup EXIT

run_mysql() {
  if [[ -n "${CLIENT_CONTAINER}" ]]; then
    docker exec -i -e MYSQL_PWD="${MYSQL_PASSWORD}" "${CLIENT_CONTAINER}" \
      mysql -h127.0.0.1 -P3306 -u"${MYSQL_USER}" "$@"
  else
    mysql --defaults-extra-file="${CNF}" "$@"
  fi
}

master_status() {
  local row
  row="$(run_mysql -N -B -e "SHOW MASTER STATUS" | head -1)"
  awk '{print $1, $2}' <<<"${row}"
}

binlog_basename() {
  run_mysql -N -B -e "SELECT @@log_bin_basename"
}

binlog_path_for() {
  local file="$1" base dir
  if [[ -n "${CLIENT_CONTAINER}" ]]; then
    base="$(binlog_basename)"
    dir="$(dirname "${base}")"
    printf '%s/%s' "${dir}" "${file}"
  else
    base="${MYSQL_BINLOG_DIR:-$(dirname "$(binlog_basename)")}"
    printf '%s/%s' "${base}" "${file}"
  fi
}

copy_binlog_from_container() {
  local src="$1" name="$2" dest
  dest="${BINLOG_TMP_DIR}/${name}"
  if [[ ! -f "${dest}" ]]; then
    MSYS_NO_PATHCONV=1 docker cp "${CLIENT_CONTAINER}:${src}" "${dest}" >/dev/null
  fi
  printf '%s' "${dest}"
}

apply_binlog_file() {
  local file="$1" start_pos="$2" stop_pos="$3"
  local path args=()
  path="$(binlog_path_for "${file}")"
  args+=(--rewrite-db="${SOURCE_DB}->${RESTORE_DB}")
  if [[ -n "${start_pos}" ]]; then args+=(--start-position="${start_pos}"); fi
  if [[ -n "${stop_pos}" ]]; then args+=(--stop-position="${stop_pos}"); fi
  case "${BINLOG_MODE}" in
    container_exec)
      docker exec "${CLIENT_CONTAINER}" mysqlbinlog "${args[@]}" "${path}" | run_mysql "${RESTORE_DB}"
      ;;
    host)
      local local_path="${path}"
      if [[ -n "${CLIENT_CONTAINER}" ]]; then
        local_path="$(copy_binlog_from_container "${path}" "${file}")"
      fi
      mysqlbinlog "${args[@]}" "${local_path}" | run_mysql "${RESTORE_DB}"
      ;;
    image)
      local local_path
      local_path="$(copy_binlog_from_container "${path}" "${file}")"
      MSYS_NO_PATHCONV=1 docker run --rm -i -v "${BINLOG_TMP_DIR}:/binlog:ro" "${MYSQL_BINLOG_CLIENT_IMAGE}"         mysqlbinlog "${args[@]}" "/binlog/${file}" | run_mysql "${RESTORE_DB}"
      ;;
    *)
      echo "pitr_drill.sh: 未初始化 mysqlbinlog 模式" >&2
      return 1
      ;;
  esac
}

# preflight：选择可用的 MySQL 8 mysqlbinlog 来源。
# 注意：官方 mysql:8.0（Oracle Linux minimal）镜像不包含 mysqlbinlog，
# 因此支持：容器自带 mysqlbinlog > 宿主机 MySQL 8 客户端 > 指定客户端镜像
# （MYSQL_BINLOG_CLIENT_IMAGE，通过 docker cp 导出 binlog 后临时挂载重放）。
host_mysqlbinlog_is_v8() {
  local version
  version="$(mysqlbinlog --no-defaults --version 2>&1 || mysqlbinlog --version 2>&1 || true)"
  [[ "${version}" =~ Ver[[:space:]]+8\. ]]
}
preflight() {
  if [[ -n "${CLIENT_CONTAINER}" ]]; then
    if docker exec "${CLIENT_CONTAINER}" sh -c 'command -v mysqlbinlog >/dev/null 2>&1'; then
      BINLOG_MODE="container_exec"
    elif command -v mysqlbinlog >/dev/null 2>&1 && host_mysqlbinlog_is_v8; then
      BINLOG_MODE="host"
    elif [[ -n "${MYSQL_BINLOG_CLIENT_IMAGE}" ]] && docker image inspect "${MYSQL_BINLOG_CLIENT_IMAGE}" >/dev/null 2>&1; then
      BINLOG_MODE="image"
    else
      echo "pitr_drill.sh: preflight 失败：容器 ${CLIENT_CONTAINER} 缺少 mysqlbinlog，宿主机也没有 MySQL 8 mysqlbinlog；请设置 MYSQL_BINLOG_CLIENT_IMAGE=mysql:8.0-debian（本地需存在该镜像）" >&2
      exit 1
    fi
  elif command -v mysqlbinlog >/dev/null 2>&1 && host_mysqlbinlog_is_v8; then
    BINLOG_MODE="host"
  else
    echo "pitr_drill.sh: preflight 失败：宿主机缺少 MySQL 8 mysqlbinlog；请安装 MySQL 8 客户端，或设置 MYSQL_CLIENT_CONTAINER 与 MYSQL_BINLOG_CLIENT_IMAGE" >&2
    exit 1
  fi
  if [[ "${BINLOG_MODE}" != "container_exec" && -n "${CLIENT_CONTAINER}" ]]; then
    BINLOG_TMP_DIR="$(mktemp -d "${WORK_WIN}/.ab-pitr-binlog-XXXXXX")"
  fi
}
preflight

STARTED_AT="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
STARTED_EPOCH="$(date +%s)"
TMP_BACKUP_DIR="$(mktemp -d "${PITR_BACKUP_DIR:-$(pwd -W 2>/dev/null || pwd)/ab-pitr-backup-XXXXXX}" 2>/dev/null || mktemp -d)"

# 1) 准备探针表与基线数据
run_mysql "${SOURCE_DB}" -e "
DROP TABLE IF EXISTS pitr_probe;
CREATE TABLE pitr_probe (id INT PRIMARY KEY, note VARCHAR(128) NOT NULL, created_at TIMESTAMP(6) DEFAULT CURRENT_TIMESTAMP(6));
INSERT INTO pitr_probe (id, note) VALUES (1,'base-1'),(2,'base-2'),(3,'base-3');
"

# 2) 基线备份（带 binlog 坐标）
DUMP_START="$(date +%s)"
OUT_LINE="$(MYSQL_CLIENT_CONTAINER="${CLIENT_CONTAINER}" MYSQL_HOST="${MYSQL_HOST}" \
  MYSQL_PORT="${MYSQL_PORT}" MYSQL_USER="${MYSQL_USER}" MYSQL_PASSWORD="${MYSQL_PASSWORD}" \
  MYSQL_DATABASE="${SOURCE_DB}" BACKUP_DIR="${TMP_BACKUP_DIR}" BACKUP_KEEP_DAYS=0 \
  BACKUP_PITR=1 BACKUP_ENCRYPTION_KEY_FILE="${BACKUP_ENCRYPTION_KEY_FILE}" \
  "${SCRIPT_DIR}/backup_mysql.sh" | grep '^backup written: ' | tail -1)"
BACKUP_FILE="${OUT_LINE#backup written: }"
DUMP_SECONDS=$(( $(date +%s) - DUMP_START ))
if [[ -z "${BACKUP_FILE}" || ! -f "${BACKUP_FILE}" ]]; then
  echo "pitr_drill.sh: 基线备份失败" >&2
  exit 1
fi
META_FILE="${BACKUP_FILE}.meta.json"
BASE_FILE="$(sed -n 's/.*"binlog_file": "\([^"]*\)".*/\1/p' "${META_FILE}")"
BASE_POS="$(sed -n 's/.*"binlog_position": \([0-9][0-9]*\).*/\1/p' "${META_FILE}")"
if [[ -z "${BASE_FILE}" || -z "${BASE_POS}" ]]; then
  echo "pitr_drill.sh: 无法从元数据解析 binlog 基线坐标" >&2
  exit 1
fi

# 3) 备份后增量变更
run_mysql "${SOURCE_DB}" -e "INSERT INTO pitr_probe (id, note) VALUES (4,'inc-1'),(5,'inc-2');"
read -r STOP_FILE STOP_POS <<<"$(master_status)"
# 4) 模拟误操作（应被 PITR 排除）
run_mysql "${SOURCE_DB}" -e "INSERT INTO pitr_probe (id, note) VALUES (6,'bad-1'),(7,'bad-2');"
read -r BAD_FILE BAD_POS <<<"$(master_status)"
if [[ -z "${STOP_FILE}" || -z "${STOP_POS}" ]]; then
  echo "pitr_drill.sh: 无法获取增量后的 binlog 坐标" >&2
  exit 1
fi

# 5) 恢复基线备份到临时库
RESTORE_START="$(date +%s)"
run_mysql -e "DROP DATABASE IF EXISTS ${RESTORE_DB}; CREATE DATABASE ${RESTORE_DB} CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;"
if [[ "${BACKUP_FILE}" == *.enc ]]; then
  if [[ -z "${BACKUP_ENCRYPTION_KEY_FILE}" || ! -f "${BACKUP_ENCRYPTION_KEY_FILE}" ]]; then
    echo "pitr_drill.sh: 加密备份需要 BACKUP_ENCRYPTION_KEY_FILE" >&2
    exit 1
  fi
  BACKUP_WIN_DIR="$(cd "$(dirname "${BACKUP_FILE}")" && (pwd -W 2>/dev/null || pwd))"
  DECRYPT_TMP="$(mktemp "${BACKUP_WIN_DIR}/.pitr-decrypt.XXXXXX")"
  openssl enc -d -aes-256-cbc -pbkdf2 -iter 200000 \
    -pass "file:${BACKUP_ENCRYPTION_KEY_FILE}" -in "${BACKUP_FILE}" -out "${DECRYPT_TMP}"
  gzip -dc "${DECRYPT_TMP}" | run_mysql "${RESTORE_DB}"
elif [[ "${BACKUP_FILE}" == *.gz ]]; then
  gzip -dc "${BACKUP_FILE}" | run_mysql "${RESTORE_DB}"
else
  run_mysql "${RESTORE_DB}" <"${BACKUP_FILE}"
fi
RESTORE_SECONDS=$(( $(date +%s) - RESTORE_START ))

# 6) 重放 binlog 到 STOP_POS（不含 bad 变更）
BINLOG_START="$(date +%s)"
BINLOG_FILES="$(run_mysql -N -B -e "SHOW BINARY LOGS" | awk '{print $1}')"
IN_RANGE=0
APPLIED_FILES=0
while IFS= read -r file; do
  [[ -z "${file}" ]] && continue
  if [[ "${file}" == "${BASE_FILE}" ]]; then IN_RANGE=1; fi
  if [[ "${IN_RANGE}" -eq 1 ]]; then
    start_pos=""
    stop_pos=""
    if [[ "${file}" == "${BASE_FILE}" ]]; then start_pos="${BASE_POS}"; fi
    if [[ "${file}" == "${STOP_FILE}" ]]; then stop_pos="${STOP_POS}"; fi
    apply_binlog_file "${file}" "${start_pos}" "${stop_pos}"
    APPLIED_FILES=$(( APPLIED_FILES + 1 ))
    if [[ "${file}" == "${STOP_FILE}" ]]; then break; fi
  fi
done <<<"${BINLOG_FILES}"
BINLOG_SECONDS=$(( $(date +%s) - BINLOG_START ))
if [[ "${APPLIED_FILES}" -eq 0 ]]; then
  echo "pitr_drill.sh: 未找到可重放的 binlog 文件（base=${BASE_FILE}, stop=${STOP_FILE}）" >&2
  exit 1
fi

# 7) 校验：基线 + 增量在，bad 不在；同时核对生产表行数
VERIFY_START="$(date +%s)"
NOTES="$(run_mysql -N -B "${RESTORE_DB}" -e "SELECT note FROM pitr_probe ORDER BY id" | tr '\n' ',' | sed 's/,$//')"
SOURCE_NOTES="$(run_mysql -N -B "${SOURCE_DB}" -e "SELECT note FROM pitr_probe ORDER BY id" | tr '\n' ',' | sed 's/,$//')"
RUN_EVENTS_RESTORED="$(run_mysql -N -B "${RESTORE_DB}" -e "SELECT COUNT(*) FROM run_events" 2>/dev/null || echo "missing")"
RUN_EVENTS_SOURCE="$(run_mysql -N -B "${SOURCE_DB}" -e "SELECT COUNT(*) FROM run_events" 2>/dev/null || echo "missing")"
PROBE_OK="true"
for want in base-1 base-2 base-3 inc-1 inc-2; do
  if [[ ",${NOTES}," != *",${want},"* ]]; then PROBE_OK="false"; fi
done
BAD_EXCLUDED="true"
for bad in bad-1 bad-2; do
  if [[ ",${NOTES}," == *",${bad},"* ]]; then BAD_EXCLUDED="false"; fi
done
if [[ "${RUN_EVENTS_RESTORED}" != "${RUN_EVENTS_SOURCE}" ]]; then PROBE_OK="false"; fi
VERIFY_SECONDS=$(( $(date +%s) - VERIFY_START ))
RTO_SECONDS=$(( $(date +%s) - RESTORE_START ))
FINISHED_AT="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
SIZE_BYTES="$(wc -c <"${BACKUP_FILE}" | tr -d ' ')"

if [[ -n "${PITR_REPORT}" ]]; then
  mkdir -p "$(dirname "${PITR_REPORT}")"
  REPORT_TMP="${PITR_REPORT}.tmp"
  BACKUP_JSON="$(json_escape "${BACKUP_FILE}")"
  NOTES_JSON="$(json_escape "${NOTES}")"
  cat >"${REPORT_TMP}" <<EOF
{
  "started_at": "${STARTED_AT}",
  "finished_at": "${FINISHED_AT}",
  "source_db": "${SOURCE_DB}",
  "restore_db": "${RESTORE_DB}",
  "backup_file": "${BACKUP_JSON}",
  "backup_size_bytes": ${SIZE_BYTES},
  "dump_seconds": ${DUMP_SECONDS},
  "restore_seconds": ${RESTORE_SECONDS},
  "binlog_apply_seconds": ${BINLOG_SECONDS},
  "verify_seconds": ${VERIFY_SECONDS},
  "rto_seconds": ${RTO_SECONDS},
  "rpo_seconds": 0,
  "binlog_base_file": "${BASE_FILE}",
  "binlog_base_position": ${BASE_POS},
  "binlog_stop_file": "${STOP_FILE}",
  "binlog_stop_position": ${STOP_POS},
  "binlog_bad_file": "${BAD_FILE}",
  "binlog_bad_position": ${BAD_POS},
  "binlog_files_applied": ${APPLIED_FILES},
  "restored_notes": "${NOTES_JSON}",
  "source_notes": "$(json_escape "${SOURCE_NOTES}")",
  "probe_ok": ${PROBE_OK},
  "bad_changes_excluded": ${BAD_EXCLUDED},
  "run_events_source": "${RUN_EVENTS_SOURCE}",
  "run_events_restored": "${RUN_EVENTS_RESTORED}"
}
EOF
  mv -f "${REPORT_TMP}" "${PITR_REPORT}"
fi

echo "pitr drill ok: base=${BASE_FILE}:${BASE_POS} stop=${STOP_FILE}:${STOP_POS} restore_seconds=${RESTORE_SECONDS} binlog_seconds=${BINLOG_SECONDS} rto_seconds=${RTO_SECONDS} probe_ok=${PROBE_OK} bad_excluded=${BAD_EXCLUDED} notes=${NOTES}"
if [[ "${PROBE_OK}" != "true" || "${BAD_EXCLUDED}" != "true" ]]; then
  echo "pitr_drill.sh: PITR 校验失败" >&2
  exit 1
fi
