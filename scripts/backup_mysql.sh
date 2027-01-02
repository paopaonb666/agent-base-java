#!/usr/bin/env bash
# MySQL 逻辑备份脚本（WP2 条目 25，配合 docs/deployment.md「备份与恢复」）。
#
# 用法：
#   MYSQL_HOST=127.0.0.1 MYSQL_USER=root MYSQL_PASSWORD=... MYSQL_DATABASE=agent_base \
#     scripts/backup_mysql.sh
#
# 生产化能力：
# - --single-transaction 一致性快照，不锁表；
# - BACKUP_PITR=1 时附加 --source-data=2（MySQL 8）或 --master-data=2（5.7 客户端），
#   把 binlog 坐标写进 dump 头部并解析到 .meta.json，供 PITR 使用；
# - BACKUP_ENCRYPTION_KEY_FILE 指向密钥文件时用 openssl AES-256-CBC + PBKDF2 加密，
#   产出 .sql.gz.enc，并在落盘前解密校验 gzip 完整性；
# - 每个备份生成 .sha256 与 .meta.json；BACKUP_OFFSITE_DIR 可复制到异地/NFS 目录；
# - BACKUP_KEEP_DAYS 清理旧备份及其校验/元数据文件；
# - MYSQL_CLIENT_CONTAINER 可指向运行中的 MySQL 容器（docker exec 执行客户端，
#   适合宿主机没有 MySQL 8 客户端的部署）。
#
# 环境变量：
#   MYSQL_HOST / MYSQL_PORT / MYSQL_USER / MYSQL_PASSWORD / MYSQL_DATABASE
#   BACKUP_DIR（默认 ./backups/mysql）
#   BACKUP_KEEP_DAYS（默认 7）
#   BACKUP_PITR（0/1，默认 0）
#   BACKUP_ENCRYPTION_KEY_FILE（可选；启用加密）
#   BACKUP_OFFSITE_DIR（可选；复制备份到异地目录）
#   MYSQL_CLIENT_CONTAINER（可选；在容器内执行 mysql/mysqldump）
set -euo pipefail

CLIENT_CONTAINER="${MYSQL_CLIENT_CONTAINER:-}"
MYSQL_DATABASE="${MYSQL_DATABASE:-agent_base}"
BACKUP_DIR="${BACKUP_DIR:-./backups/mysql}"
BACKUP_ENCRYPTION_KEY_FILE="${BACKUP_ENCRYPTION_KEY_FILE:-}"

json_escape() {
  printf '%s' "$1" | sed 's/\\/\\\\/g; s/"/\\"/g'
}

# --verify [FILE]：仅校验已有备份（校验和 + 解密/ gzip 完整性 + 核心表 DDL），不连接数据库。
if [[ "${1:-}" == "--verify" ]]; then
  TARGET="${2:-}"
  if [[ -z "${TARGET}" ]]; then
    TARGET="$(find "${BACKUP_DIR}" -type f \( -name "${MYSQL_DATABASE}-*.sql.gz" -o -name "${MYSQL_DATABASE}-*.sql.gz.enc" \) -printf '%T@ %p\n' 2>/dev/null | sort -nr | head -1 | cut -d' ' -f2-)"
  fi
  if [[ -z "${TARGET}" || ! -f "${TARGET}" ]]; then
    echo "backup_mysql.sh: 未找到待校验备份文件" >&2
    exit 1
  fi
  if [[ -f "${TARGET}.sha256" ]]; then
    EXPECTED="$(awk '{print $1}' "${TARGET}.sha256")"
    ACTUAL="$(sha256sum "${TARGET}" | awk '{print $1}')"
    if [[ "${EXPECTED}" != "${ACTUAL}" ]]; then
      echo "backup_mysql.sh: sha256 校验失败: ${TARGET}" >&2
      exit 1
    fi
  fi
  VERIFY_TMP=""
  trap 'rm -f "${VERIFY_TMP:+${VERIFY_TMP}}"' EXIT
  BODY_FILE="${TARGET}"
  if [[ "${TARGET}" == *.enc ]]; then
    if [[ -z "${BACKUP_ENCRYPTION_KEY_FILE}" || ! -f "${BACKUP_ENCRYPTION_KEY_FILE}" ]]; then
      echo "backup_mysql.sh: 加密备份需要 BACKUP_ENCRYPTION_KEY_FILE 才能校验" >&2
      exit 1
    fi
    TARGET_DIR="$(cd "$(dirname "${TARGET}")" && (pwd -W 2>/dev/null || pwd))"
    VERIFY_TMP="$(mktemp "${TARGET_DIR}/.verify.XXXXXX")"
    openssl enc -d -aes-256-cbc -pbkdf2 -iter 200000 \
      -pass "file:${BACKUP_ENCRYPTION_KEY_FILE}" -in "${TARGET}" -out "${VERIFY_TMP}"
    BODY_FILE="${VERIFY_TMP}"
  fi
  gzip -t "${BODY_FILE}"
  VERIFY_ERR="$(gzip -dc "${BODY_FILE}" 2>/dev/null | awk '
    BEGIN { n=split("thread_index runs usage_records", names, " "); for (i=1;i<=n;i++) missing[names[i]]=1; has=0 }
    /CREATE TABLE/ { has=1; for (k in missing) if (index($0, "`" k "`")>0) delete missing[k] }
    END { if (!has) print "NO_DDL"; for (k in missing) print "MISSING " k }
  ')"
  if [[ -n "${VERIFY_ERR}" ]]; then
    echo "backup_mysql.sh: 备份校验失败 (${VERIFY_ERR}): ${TARGET}" >&2
    exit 1
  fi
  echo "backup verified: ${TARGET}"
  exit 0
fi

MYSQL_HOST="${MYSQL_HOST:-127.0.0.1}"
MYSQL_PORT="${MYSQL_PORT:-3306}"
MYSQL_USER="${MYSQL_USER:-root}"
MYSQL_PASSWORD="${MYSQL_PASSWORD:-}"
MYSQL_DATABASE="${MYSQL_DATABASE:-agent_base}"
BACKUP_DIR="${BACKUP_DIR:-./backups/mysql}"
BACKUP_KEEP_DAYS="${BACKUP_KEEP_DAYS:-7}"
BACKUP_PITR="${BACKUP_PITR:-0}"
BACKUP_OFFSITE_DIR="${BACKUP_OFFSITE_DIR:-}"

if [[ -z "${MYSQL_PASSWORD}" ]]; then
  echo "backup_mysql.sh: MYSQL_PASSWORD 不能为空" >&2
  exit 1
fi
if [[ -n "${CLIENT_CONTAINER}" ]]; then
  if ! command -v docker >/dev/null 2>&1; then
    echo "backup_mysql.sh: MYSQL_CLIENT_CONTAINER 需要 docker" >&2
    exit 1
  fi
else
  if ! command -v mysqldump >/dev/null 2>&1; then
    echo "backup_mysql.sh: 未找到 mysqldump（请安装 mysql-client 或设置 MYSQL_CLIENT_CONTAINER）" >&2
    exit 1
  fi
fi
if [[ -n "${BACKUP_ENCRYPTION_KEY_FILE}" && ! -f "${BACKUP_ENCRYPTION_KEY_FILE}" ]]; then
  echo "backup_mysql.sh: BACKUP_ENCRYPTION_KEY_FILE 不存在: ${BACKUP_ENCRYPTION_KEY_FILE}" >&2
  exit 1
fi
if [[ -n "${BACKUP_ENCRYPTION_KEY_FILE}" ]] && ! command -v openssl >/dev/null 2>&1; then
  echo "backup_mysql.sh: 加密备份需要 openssl" >&2
  exit 1
fi

# MySQL option-file 值转义：反斜杠、双引号、换行/回车/制表符按解析规则转义，
# 并用双引号包裹，避免密码中的 #、空格、引号破坏 defaults 文件结构。
mysql_option_quote() {
  local value="$1"
  value="${value//\\/\\\\}"
  value="${value//\"/\\\"}"
  value="${value//$'\n'/\\n}"
  value="${value//$'\r'/\\r}"
  value="${value//$'\t'/\\t}"
  printf -v "$2" '"%s"' "${value}"
}

mkdir -p "${BACKUP_DIR}"
umask 077
CNF=""
TMP_OUT=""
TMP_ENC=""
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
fi
trap 'rm -f "${CNF:+${CNF}}" "${TMP_OUT:+${TMP_OUT}}" "${TMP_ENC:+${TMP_ENC}}"' EXIT

run_mysqldump() {
  if [[ -n "${CLIENT_CONTAINER}" ]]; then
    docker exec -i -e MYSQL_PWD="${MYSQL_PASSWORD}" "${CLIENT_CONTAINER}" \
      mysqldump -h127.0.0.1 -P3306 -u"${MYSQL_USER}" "$@"
  else
    mysqldump --defaults-extra-file="${CNF}" "$@"
  fi
}

mysqldump_supports_source_data() {
  if [[ -n "${CLIENT_CONTAINER}" ]]; then
    docker exec "${CLIENT_CONTAINER}" mysqldump --help 2>/dev/null | grep -q -- '--source-data'
  else
    mysqldump --help 2>/dev/null | grep -q -- '--source-data'
  fi
}

DUMP_ARGS=(--single-transaction --quick --routines --triggers --events --set-gtid-purged=OFF)
if [[ "${BACKUP_PITR}" == "1" ]]; then
  if mysqldump_supports_source_data; then
    DUMP_ARGS+=(--source-data=2)
  else
    DUMP_ARGS+=(--master-data=2)
  fi
fi

STARTED_EPOCH="$(date +%s)"
STAMP="$(date +%Y%m%d-%H%M%S)"
BASE_OUT="${BACKUP_DIR}/${MYSQL_DATABASE}-${STAMP}.sql.gz"
TMP_OUT="$(mktemp "${BACKUP_DIR}/.${MYSQL_DATABASE}-${STAMP}.XXXXXX")"
if ! run_mysqldump "${DUMP_ARGS[@]}" "${MYSQL_DATABASE}" | gzip -9 >"${TMP_OUT}"; then
  echo "backup_mysql.sh: mysqldump 失败" >&2
  exit 1
fi
gzip -t "${TMP_OUT}"

BINLOG_FILE=""
BINLOG_POSITION=""
if [[ "${BACKUP_PITR}" == "1" ]]; then
  BINLOG_LINE="$(gzip -dc "${TMP_OUT}" 2>/dev/null | awk 'NR<=200 && /CHANGE (REPLICATION SOURCE|MASTER) TO/{print; exit}' || true)"
  BINLOG_FILE="$(sed -n "s/.*\(SOURCE_LOG_FILE\|MASTER_LOG_FILE\)='\([^']*\)'.*/\2/p" <<<"${BINLOG_LINE}")"
  BINLOG_POSITION="$(sed -n "s/.*\(SOURCE_LOG_POS\|MASTER_LOG_POS\)=\([0-9][0-9]*\).*/\2/p" <<<"${BINLOG_LINE}")"
  if [[ -z "${BINLOG_FILE}" || -z "${BINLOG_POSITION}" ]]; then
    echo "backup_mysql.sh: BACKUP_PITR=1 但未能从 dump 解析 binlog 坐标" >&2
    exit 1
  fi
fi

ENCRYPTED="false"
if [[ -n "${BACKUP_ENCRYPTION_KEY_FILE}" ]]; then
  TMP_ENC="$(mktemp "${BACKUP_DIR}/.${MYSQL_DATABASE}-${STAMP}.XXXXXX.enc")"
  openssl enc -aes-256-cbc -pbkdf2 -iter 200000 -salt \
    -pass "file:${BACKUP_ENCRYPTION_KEY_FILE}" -in "${TMP_OUT}" -out "${TMP_ENC}"
  openssl enc -d -aes-256-cbc -pbkdf2 -iter 200000 \
    -pass "file:${BACKUP_ENCRYPTION_KEY_FILE}" -in "${TMP_ENC}" | gzip -t
  OUT="${BASE_OUT}.enc"
  mv -f "${TMP_ENC}" "${OUT}"
  TMP_ENC=""
  rm -f "${TMP_OUT}"
  TMP_OUT=""
  ENCRYPTED="true"
else
  OUT="${BASE_OUT}"
  mv -f "${TMP_OUT}" "${OUT}"
  TMP_OUT=""
fi

SHA256="$(sha256sum "${OUT}" | awk '{print $1}')"
printf '%s  %s\n' "${SHA256}" "$(basename "${OUT}")" >"${OUT}.sha256"
SIZE_BYTES="$(wc -c <"${OUT}" | tr -d ' ')"
DURATION_SECONDS=$(( $(date +%s) - STARTED_EPOCH ))
CREATED_AT="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
OUT_JSON="$(json_escape "${OUT}")"
DB_JSON="$(json_escape "${MYSQL_DATABASE}")"
cat >"${OUT}.meta.json" <<EOF
{
  "database": "${DB_JSON}",
  "backup_file": "${OUT_JSON}",
  "created_at": "${CREATED_AT}",
  "size_bytes": ${SIZE_BYTES},
  "sha256": "${SHA256}",
  "encrypted": ${ENCRYPTED},
  "pitr": $([[ "${BACKUP_PITR}" == "1" ]] && echo true || echo false),
  "binlog_file": "${BINLOG_FILE}",
  "binlog_position": ${BINLOG_POSITION:-0},
  "duration_seconds": ${DURATION_SECONDS}
}
EOF

if [[ -n "${BACKUP_OFFSITE_DIR}" ]]; then
  mkdir -p "${BACKUP_OFFSITE_DIR}"
  cp -f "${OUT}" "${OUT}.sha256" "${OUT}.meta.json" "${BACKUP_OFFSITE_DIR}/"
fi

if [[ "${BACKUP_KEEP_DAYS}" =~ ^[0-9]+$ ]] && [[ "${BACKUP_KEEP_DAYS}" -gt 0 ]]; then
  while IFS= read -r old; do
    [[ -z "${old}" ]] && continue
    rm -f "${old}" "${old}.sha256" "${old}.meta.json"
  done < <(find "${BACKUP_DIR}" -maxdepth 1 -type f \
    \( -name "${MYSQL_DATABASE}-*.sql.gz" -o -name "${MYSQL_DATABASE}-*.sql.gz.enc" \) \
    -mtime +"${BACKUP_KEEP_DAYS}" 2>/dev/null)
fi

echo "backup written: ${OUT}"
echo "backup metadata: ${OUT}.meta.json"
