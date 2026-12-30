#!/usr/bin/env bash
# W6 T20 真 compose `docker stop`（无 -t，按 stop_grace_period: 45s）+ 长工具 drain e2e。
#
# 前置：已构建镜像（默认 agent-base-java:ci），runner 可运行 docker compose。
# 流程：compose 起 mysql/redis/logqueue/app + run-worker（MCP streamable_http 慢工具）
# → 创建 run → 慢工具在途 → `docker compose stop run-worker`（不发 -t，走 compose
# stop_grace_period 45s）→ worker1 在 RUN_DRAIN_TIMEOUT_SECONDS=2 内让出 queued
# （attempt 净减 1，工具记 abort 不记 end）→ `docker compose start run-worker`
# 从 cursor.next 续跑成功（attempt 回到 1，starts=2 / ends=1）。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"
PY="${PYTHON_BIN:-python3}"
JAVA_IMAGE="${E2E_IMAGE:-agent-base-java:ci}"
LOG_DIR="${E2E_LOG_DIR:-$(mktemp -d "${TMPDIR:-/tmp}/agent-base-docker-stop.XXXXXX")}"
mkdir -p "$LOG_DIR"
COUNT_FILE="$LOG_DIR/mcp-http-count.jsonl"
OVERRIDE_FILE="$LOG_DIR/compose-override.yml"
ENV_FILE="$ROOT/.env"
BACKUP_ENV="$LOG_DIR/env.backup"
HAD_ENV=0
if [ -f "$ENV_FILE" ]; then
  HAD_ENV=1
  cp "$ENV_FILE" "$BACKUP_ENV"
fi
MOCK_PIDS=()
COMPOSE=(docker compose -p agent-base-e2e -f docker-compose.yml -f "$OVERRIDE_FILE" --profile run-worker)

cleanup() {
  "${COMPOSE[@]}" down -v --remove-orphans >/dev/null 2>&1 || true
  for pid in "${MOCK_PIDS[@]:-}"; do
    kill "$pid" 2>/dev/null || true
  done
  if [ "$HAD_ENV" = "1" ]; then
    cp "$BACKUP_ENV" "$ENV_FILE"
  else
    rm -f "$ENV_FILE"
  fi
  rm -f "$OVERRIDE_FILE"
}

on_exit() {
  rc=$?
  if [ "$rc" -ne 0 ]; then
    echo "[docker-stop-e2e] 失败，输出 compose 诊断..." >&2
    "${COMPOSE[@]}" ps -a >&2 || true
    "${COMPOSE[@]}" logs --tail=100 app run-worker mysql redis logqueue >&2 || true
    for f in "$LOG_DIR/mock-llm.log" "$LOG_DIR/mock-mcp.log" "$COUNT_FILE"; do
      if [ -f "$f" ]; then
        echo "----- $f tail -----" >&2
        tail -50 "$f" >&2 || true
      fi
    done
  fi
  cleanup
  exit "$rc"
}
trap on_exit EXIT

wait_http() {
  local url="$1"
  local tries="${2:-120}"
  for _ in $(seq 1 "$tries"); do
    if curl -fsS "$url" >/dev/null 2>&1; then
      return 0
    fi
    sleep 1
  done
  echo "[docker-stop-e2e] 等待 $url 超时" >&2
  return 1
}

wait_log() {
  local file="$1"
  local pattern="$2"
  local tries="${3:-60}"
  for _ in $(seq 1 "$tries"); do
    if grep -q "$pattern" "$file" 2>/dev/null; then
      return 0
    fi
    sleep 0.5
  done
  echo "[docker-stop-e2e] $file 未出现 $pattern" >&2
  return 1
}

get_run() {
  curl -fsS "http://127.0.0.1:8000/v1/runs/$1" -H "X-User-Id: alice"
}

wait_run_field() {
  local run_id="$1"
  local key="$2"
  local expected="$3"
  local tries="${4:-60}"
  local body=""
  for _ in $(seq 1 "$tries"); do
    body="$(get_run "$run_id" 2>/dev/null || true)"
    if [ -n "$body" ] && python3 - "$key" "$expected" "$body" <<'PY'
import json, sys
key, expected, body = sys.argv[1], sys.argv[2], sys.argv[3]
data = json.loads(body)
raise SystemExit(0 if str(data.get(key)) == expected else 1)
PY
    then
      printf '%s' "$body"
      return 0
    fi
    sleep 1
  done
  echo "[docker-stop-e2e] run $run_id 字段 $key 未达到 $expected：$body" >&2
  return 1
}

wait_status() {
  local run_id="$1"
  local wanted="$2"
  local tries="${3:-60}"
  local body=""
  for _ in $(seq 1 "$tries"); do
    body="$(get_run "$run_id" 2>/dev/null || true)"
    if [ -n "$body" ] && python3 - "$wanted" "$body" <<'PY'
import json, sys
wanted, body = set(sys.argv[1].split(",")), sys.argv[2]
data = json.loads(body)
raise SystemExit(0 if data.get("status") in wanted else 1)
PY
    then
      printf '%s' "$body"
      return 0
    fi
    sleep 1
  done
  echo "[docker-stop-e2e] run $run_id 未进入状态 $wanted：$body" >&2
  return 1
}

count_event() {
  python3 - "$COUNT_FILE" "$1" <<'PY'
import json, os, sys
path, wanted = sys.argv[1], sys.argv[2]
count = 0
if os.path.isfile(path):
    with open(path, encoding="utf-8") as fh:
        for line in fh:
            line = line.strip()
            if not line:
                continue
            try:
                if json.loads(line).get("event") == wanted:
                    count += 1
            except Exception:
                pass
print(count)
PY
}

# 1) 构建测试 env / compose override / mock 服务
cat > "$ENV_FILE" <<'ENV'
ENV=development
LLM_PROVIDER=openai-compatible
LLM_API_KEY=test
LLM_BASE_URL=http://host.docker.internal:19999/v1
LLM_MODEL=tool
MEMORY_ENABLED=false
RUN_EXECUTION_MODE=queue
RUN_QUEUE_NAME=agent-base.runs.docker
RUN_LIVE_STREAM=off
RUN_OUTBOX_RELAY_ENABLED=true
REDIS_ENABLED=true
REDIS_URL=redis://redis:6379/0
CHECKPOINTER_BACKEND=mysql
RUN_QUEUE_URL=amqp://agentbase:agentbase@logqueue:5672/%2F
LOG_QUEUE_URL=amqp://agentbase:agentbase@logqueue:5672/%2F
TASK_QUEUE_URL=amqp://agentbase:agentbase@logqueue:5672/%2F
TASK_QUEUE_ENABLED=false
LOG_QUEUE_ENABLED=false
ENV

cat > "$OVERRIDE_FILE" <<'YAML'
services:
  app:
    extra_hosts:
      - "host.docker.internal:host-gateway"
  run-worker:
    extra_hosts:
      - "host.docker.internal:host-gateway"
    environment:
      RUN_DRAIN_TIMEOUT_SECONDS: "2"
      LLM_MODEL: "tool"
      LLM_BASE_URL: "http://host.docker.internal:19999/v1"
      MCP_ENABLED: "true"
      MCP_SERVERS_JSON: '{"slow":{"transport":"streamable_http","url":"http://host.docker.internal:19997/mcp","timeout_seconds":30}}'
YAML

docker tag "$JAVA_IMAGE" agent-base-java:local

E2E_MOCK_BIND=0.0.0.0 E2E_TOOL_CALL_SECONDS=12 \
  "$PY" scripts/e2e/mock_llm_stdlib.py 19999 > "$LOG_DIR/mock-llm.log" 2>&1 &
MOCK_PIDS+=("$!")
E2E_MCP_BIND=0.0.0.0 \
  "$PY" scripts/e2e/mock_mcp_http.py 19997 "$COUNT_FILE" > "$LOG_DIR/mock-mcp.log" 2>&1 &
MOCK_PIDS+=("$!")
wait_http "http://127.0.0.1:19999/health" 30
wait_http "http://127.0.0.1:19997/health" 30

# 2) 校验 compose 声明的 stop_grace_period 为 45s
"${COMPOSE[@]}" config | grep -Eq 'stop_grace_period: 45s' || {
  echo "[docker-stop-e2e] compose run-worker 缺少 stop_grace_period: 45s" >&2
  exit 1
}

# 3) 起依赖 + app + worker1
"${COMPOSE[@]}" up -d --no-build mysql redis logqueue app
wait_http "http://127.0.0.1:8000/health" 150
"${COMPOSE[@]}" up -d --no-build run-worker
# 等 run-worker 真正声明队列并启动 consumer 后再建 run，避免首条 outbox 在队列创建前发布丢失。
worker_ready=""
for _ in $(seq 1 60); do
  if "${COMPOSE[@]}" logs --no-color run-worker 2>&1 | grep -q "run-consumer: 已启动"; then
    worker_ready=1
    break
  fi
  sleep 1
done
if [ -z "$worker_ready" ]; then
  echo "[docker-stop-e2e] 等待 run-worker consumer 就绪超时" >&2
  exit 1
fi

thread_id="e2e-docker-stop-$(date +%s)"
code="$(curl -s -o "$LOG_DIR/create.json" -w '%{http_code}' -X POST \
  "http://127.0.0.1:8000/v1/runs" \
  -H "Content-Type: application/json" -H "X-User-Id: alice" \
  -d "{\"module\":\"chat\",\"thread_id\":\"$thread_id\",\"message\":\"T20 compose docker stop\"}")"
if [ "$code" != "202" ]; then
  echo "[docker-stop-e2e] 创建 run 失败：HTTP $code $(cat "$LOG_DIR/create.json" 2>/dev/null)" >&2
  exit 1
fi
run_id="$("$PY" -c 'import json,sys; print(json.load(open(sys.argv[1]))["run_id"])' "$LOG_DIR/create.json")"
echo "[docker-stop-e2e] run=$run_id"

running="$(wait_status "$run_id" running 60)"
attempt_before="$("$PY" -c 'import json,sys; print(json.loads(sys.argv[1]).get("attempt"))' "$running")"
if [ "$attempt_before" != "1" ]; then
  echo "[docker-stop-e2e] claim 后 attempt 应为 1：$running" >&2
  exit 1
fi
for _ in $(seq 1 60); do
  if [ "$(count_event start)" -ge 1 ]; then
    break
  fi
  sleep 0.5
done
if [ "$(count_event start)" -lt 1 ]; then
  echo "[docker-stop-e2e] 等待慢工具 start 超时" >&2
  exit 1
fi

# 4) compose stop（无 -t，走 stop_grace_period 45s）
stop_start="$(date +%s)"
"${COMPOSE[@]}" stop run-worker
stop_elapsed="$(( $(date +%s) - stop_start ))"
echo "[docker-stop-e2e] compose stop run-worker 用时 ${stop_elapsed}s"
if [ "$stop_elapsed" -ge 45 ]; then
  echo "[docker-stop-e2e] compose stop 触发 SIGKILL（${stop_elapsed}s ≥ 45s）" >&2
  exit 1
fi

queued="$(wait_status "$run_id" queued 15)"
attempt_after="$("$PY" -c 'import json,sys; print(json.loads(sys.argv[1]).get("attempt"))' "$queued")"
if [ "$attempt_after" != "0" ]; then
  echo "[docker-stop-e2e] drain 让出后 attempt 应净减 1（0）：$queued" >&2
  exit 1
fi
sleep 1
if [ "$(count_event start)" != "1" ] || [ "$(count_event end)" != "0" ]; then
  echo "[docker-stop-e2e] worker1 工具应被中止（start=1/end=0）：$(cat "$COUNT_FILE" 2>/dev/null)" >&2
  exit 1
fi

# 5) 重启 worker（同 compose 服务），从 cursor.next 续跑完成
"${COMPOSE[@]}" start run-worker
final="$(wait_status "$run_id" succeeded,failed,cancelled,resumed 75)"
final_status="$("$PY" -c 'import json,sys; print(json.loads(sys.argv[1]).get("status"))' "$final")"
final_attempt="$("$PY" -c 'import json,sys; print(json.loads(sys.argv[1]).get("attempt"))' "$final")"
if [ "$final_status" != "succeeded" ] || [ "$final_attempt" != "$attempt_before" ]; then
  echo "[docker-stop-e2e] 新 worker 续跑未成功或 attempt 未回到原值：$final" >&2
  exit 1
fi
if [ "$(count_event start)" != "2" ] || [ "$(count_event end)" != "1" ]; then
  echo "[docker-stop-e2e] 工具计数应 starts=2/ends=1：$(cat "$COUNT_FILE" 2>/dev/null)" >&2
  exit 1
fi
echo "[docker-stop-e2e] OK run=$run_id attempt=$attempt_before -> queued -> $final_status stop=${stop_elapsed}s starts=2 ends=1"
