#!/usr/bin/env bash
# W6 e2e 全套编排（CI 真 MySQL 8 + Redis 7 + RabbitMQ 3）：
#  1) 消息树 e2e（memory 后端 + mock_llm.py / tree_check.py，需 pip 安装 httpx/fastapi/uvicorn）
#  2) queue 模式 run 协议两档 live（RUN_LIVE_STREAM=redis-stream 与 off）
#  3) T3 独立 Python 抓流 Oracle（off 双实例断线重连 + live 归一 + 直读 run_events）
#  4) 真 SIGTERM drain（独立 worker 进程，慢 LLM 在途 → 让出 queued → 新 worker 续跑成功）
#  5) T20 真长工具 SIGTERM drain（MCP slow_sleep 在途 → 协作中止 → cursor.next 续跑）
#  6) 真进程接管 fencing（T1 kill -9 / T15 SIGSTOP 僵尸 + SIGCONT 零迟到写入 + 工具计数）
# 可用 E2E_SKIP_TREE=1 / E2E_SKIP_QUEUE=1 跳过对应段（本地无中间件时用）。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"
PY="${PYTHON_BIN:-python3}"
JAVA="${JAVA_BIN:-java}"
LOG_DIR="${E2E_LOG_DIR:-$(mktemp -d "${TMPDIR:-/tmp}/agent-base-e2e.XXXXXX")}"
mkdir -p "$LOG_DIR"
export E2E_LOG_DIR="$LOG_DIR"

MEM_JAR="$(ls agent-base-memory/target/agent-base-memory-*-exec.jar 2>/dev/null | head -1 || true)"
if [ -z "$MEM_JAR" ]; then
  echo "[e2e] 找不到 agent-base-memory exec jar，请先 mvn -B -DskipTests package" >&2
  exit 2
fi

PIDS=()
cleanup() {
  for pid in "${PIDS[@]:-}"; do
    kill "$pid" 2>/dev/null || true
  done
  sleep 0.5
  for pid in "${PIDS[@]:-}"; do
    kill -9 "$pid" 2>/dev/null || true
  done
}
trap cleanup EXIT

wait_http() {
  local url="$1"
  for _ in $(seq 1 90); do
    if curl -fsS "$url" >/dev/null 2>&1; then
      return 0
    fi
    sleep 1
  done
  echo "[e2e] 等待 $url 超时" >&2
  return 1
}

wait_log() {
  local file="$1" pattern="$2"
  for _ in $(seq 1 60); do
    if grep -q "$pattern" "$file" 2>/dev/null; then
      return 0
    fi
    sleep 0.5
  done
  echo "[e2e] 日志 $file 未出现 $pattern" >&2
  tail -50 "$file" >&2 || true
  return 1
}

MOCK_STDLIB_PORT="${E2E_MOCK_PORT:-19999}"
"$PY" scripts/e2e/mock_llm_stdlib.py "$MOCK_STDLIB_PORT" > "$LOG_DIR/mock-llm-stdlib.log" 2>&1 &
PIDS+=("$!")
wait_http "http://127.0.0.1:$MOCK_STDLIB_PORT/health"

TREE_PORT="${E2E_TREE_PORT:-18080}"
if [ "${E2E_SKIP_TREE:-0}" != "1" ]; then
  echo "[e2e] 1/6 消息树 e2e（memory 后端）"
  MOCK_FASTAPI_PORT="${E2E_MOCK_FASTAPI_PORT:-19998}"
  "$PY" scripts/e2e/mock_llm.py "$MOCK_FASTAPI_PORT" > "$LOG_DIR/mock-llm.log" 2>&1 &
  MOCK_LLM_PID=$!
  PIDS+=("$MOCK_LLM_PID")
  sleep 1
  LLM_PROVIDER=openai-compatible LLM_API_KEY=test \
  LLM_BASE_URL="http://127.0.0.1:$MOCK_FASTAPI_PORT/v1" LLM_MODEL=mock \
  CHECKPOINTER_BACKEND=memory REDIS_ENABLED=false MEMORY_ENABLED=false \
  "$JAVA" -jar "$MEM_JAR" --server.port="$TREE_PORT" > "$LOG_DIR/app-tree.log" 2>&1 &
  APP_TREE_PID=$!
  PIDS+=("$APP_TREE_PID")
  wait_http "http://127.0.0.1:$TREE_PORT/health"
  "$PY" scripts/e2e/tree_check.py --base-url "http://127.0.0.1:$TREE_PORT"
  kill "$APP_TREE_PID" "$MOCK_LLM_PID" 2>/dev/null || true
  wait "$APP_TREE_PID" 2>/dev/null || true
  wait "$MOCK_LLM_PID" 2>/dev/null || true
else
  echo "[e2e] 跳过消息树 e2e（E2E_SKIP_TREE=1）"
fi

if [ "${E2E_SKIP_QUEUE:-0}" != "1" ]; then
  echo "[e2e] 2/6 queue 模式 run 协议两档 live"
  MYSQL_HOST="${CHECKPOINTER_MYSQL_HOST:-127.0.0.1}"
  MYSQL_PORT="${CHECKPOINTER_MYSQL_PORT:-3306}"
  MYSQL_USER="${CHECKPOINTER_MYSQL_USER:-root}"
  MYSQL_PASSWORD="${CHECKPOINTER_MYSQL_PASSWORD:-agent_test_pw}"
  MYSQL_DATABASE="${CHECKPOINTER_MYSQL_DATABASE:-agent_base_test}"
  RUN_QUEUE_URL="${RUN_QUEUE_URL:-amqp://guest:guest@127.0.0.1:5672/%2F}"
  REDIS_URL="${REDIS_URL:-redis://127.0.0.1:6379/0}"
  export CHECKPOINTER_MYSQL_HOST="$MYSQL_HOST" CHECKPOINTER_MYSQL_PORT="$MYSQL_PORT"
  export CHECKPOINTER_MYSQL_USER="$MYSQL_USER" CHECKPOINTER_MYSQL_PASSWORD="$MYSQL_PASSWORD"
  export CHECKPOINTER_MYSQL_DATABASE="$MYSQL_DATABASE"
  export REDIS_URL RUN_QUEUE_URL
  # SIGTERM 段由 Python 直接 spawn worker，所需配置必须 export 进子进程环境
  export LLM_PROVIDER=openai-compatible LLM_API_KEY=test
  export LLM_BASE_URL="http://127.0.0.1:$MOCK_STDLIB_PORT/v1" LLM_MODEL=mock
  export MEMORY_ENABLED=false RUN_EXECUTION_MODE=queue
  export RUN_QUEUE_NAME=agent-base.runs.e2e
  export RUN_OUTBOX_RELAY_ENABLED=true RUN_REAPER_INTERVAL_SECONDS=5

  common_env=(
    "LLM_PROVIDER=openai-compatible" "LLM_API_KEY=test"
    "LLM_BASE_URL=http://127.0.0.1:$MOCK_STDLIB_PORT/v1" "LLM_MODEL=mock"
    "CHECKPOINTER_BACKEND=mysql" "MEMORY_ENABLED=false"
    "RUN_EXECUTION_MODE=queue" "RUN_QUEUE_NAME=agent-base.runs.e2e"
    "RUN_OUTBOX_RELAY_ENABLED=true" "RUN_REAPER_INTERVAL_SECONDS=5"
  )

  env "${common_env[@]}" RUN_LIVE_STREAM=redis-stream \
    "$JAVA" -jar "$MEM_JAR" --server.port=18081 > "$LOG_DIR/app-live.log" 2>&1 &
  APP_LIVE_PID=$!
  PIDS+=("$APP_LIVE_PID")
  env "${common_env[@]}" RUN_LIVE_STREAM=off \
    "$JAVA" -jar "$MEM_JAR" --server.port=18082 > "$LOG_DIR/app-off.log" 2>&1 &
  APP_OFF_PID=$!
  PIDS+=("$APP_OFF_PID")
  env "${common_env[@]}" RUN_LIVE_STREAM=off \
    "$JAVA" -jar "$MEM_JAR" --server.port=18083 > "$LOG_DIR/app-off-b.log" 2>&1 &
  APP_OFF_B_PID=$!
  PIDS+=("$APP_OFF_B_PID")
  wait_http "http://127.0.0.1:18081/health"
  wait_http "http://127.0.0.1:18082/health"
  wait_http "http://127.0.0.1:18083/health"

  env "${common_env[@]}" RUN_LIVE_STREAM=redis-stream \
    RUN_WORKER_RELAY_ENABLED=true RUN_WORKER_MAINTENANCE_ENABLED=true \
    RUN_DRAIN_TIMEOUT_SECONDS=2 \
    "$JAVA" -Dloader.main=io.github.paopaonb666.agentbase.entrypoints.worker.RunWorkerMain \
    -cp "$MEM_JAR" org.springframework.boot.loader.launch.PropertiesLauncher \
    > "$LOG_DIR/worker-fast.log" 2>&1 &
  WORKER_FAST_PID=$!
  PIDS+=("$WORKER_FAST_PID")
  wait_log "$LOG_DIR/worker-fast.log" "run-consumer: 已启动"

  "$PY" scripts/e2e/run_protocol_e2e.py --base-url http://127.0.0.1:18081 --tier live --user alice
  "$PY" scripts/e2e/run_protocol_e2e.py --base-url http://127.0.0.1:18082 --tier off --user bob

  kill -TERM "$WORKER_FAST_PID" 2>/dev/null || true
  wait "$WORKER_FAST_PID" 2>/dev/null || true

  echo "[e2e] 3/6 T3 独立 Python 抓流 Oracle"
  "$PY" scripts/e2e/run_t3_oracle_e2e.py \
    --base-url-off-a http://127.0.0.1:18082 \
    --base-url-off-b http://127.0.0.1:18083 \
    --base-url-live http://127.0.0.1:18081 \
    --worker-jar "$MEM_JAR"

  echo "[e2e] 4/6 真 SIGTERM drain（慢 LLM 在途）"
  "$PY" scripts/e2e/run_queue_sigterm_e2e.py --base-url http://127.0.0.1:18081 \
    --worker-jar "$MEM_JAR" --drain-timeout 2

  echo "[e2e] 5/6 T20 真长工具 SIGTERM drain"
  "$PY" scripts/e2e/run_long_tool_drain_e2e.py --base-url http://127.0.0.1:18081 \
    --base-url-off http://127.0.0.1:18082 \
    --worker-jar "$MEM_JAR" --drain-timeout 2

  echo "[e2e] 6/6 真进程接管 fencing（T1 kill -9 / T15 SIGSTOP + 工具计数）"
  "$PY" scripts/e2e/run_fencing_e2e.py --base-url http://127.0.0.1:18081 \
    --worker-jar "$MEM_JAR"

  kill "$APP_LIVE_PID" "$APP_OFF_PID" "$APP_OFF_B_PID" 2>/dev/null || true
  wait "$APP_LIVE_PID" 2>/dev/null || true
  wait "$APP_OFF_PID" 2>/dev/null || true
  wait "$APP_OFF_B_PID" 2>/dev/null || true
else
  echo "[e2e] 跳过 queue 模式 e2e（E2E_SKIP_QUEUE=1）"
fi

echo "[e2e] ALL PASS（日志：$LOG_DIR）"
