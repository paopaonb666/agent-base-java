#!/usr/bin/env bash
# HA 栈便捷入口：docker compose -f docker-compose.ha.yml 的薄封装。
# 用法：scripts/chaos/ha_stack.sh up|down|status|logs [service]
set -euo pipefail
cd "$(dirname "$0")/../.."
PROJECT="${HA_PROJECT_NAME:-agent-base-ha}"
FILE="${HA_COMPOSE_FILE:-docker-compose.ha.yml}"
cmd="${1:-status}"
shift || true
case "$cmd" in
  up)
    docker compose -p "$PROJECT" -f "$FILE" up -d --build "$@"
    ;;
  down)
    docker compose -p "$PROJECT" -f "$FILE" down --remove-orphans "$@"
    ;;
  status)
    docker compose -p "$PROJECT" -f "$FILE" ps "$@"
    ;;
  logs)
    docker compose -p "$PROJECT" -f "$FILE" logs --tail=200 "$@"
    ;;
  *)
    echo "usage: $0 up|down|status|logs [args...]" >&2
    exit 2
    ;;
esac
