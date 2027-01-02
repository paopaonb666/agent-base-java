#!/usr/bin/env bash
# 从 contracts/openapi.yaml 生成 Java/TypeScript 客户端，或校验仓库内轻量 SDK。
# 用法：scripts/contracts/gen_clients.sh [--check]
# 无 openapi-generator-cli 时：使用 clients/java 与 clients/typescript 内维护的
# 轻量 SDK（覆盖治理/回放/隐私/Run 主端点）并执行编译校验。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
SPEC="${ROOT}/contracts/openapi.yaml"
OUT_JAVA="${ROOT}/clients/java/generated"
OUT_TS="${ROOT}/clients/typescript/generated"
CHECK_ONLY="${1:-}"

to_native() {
  if command -v cygpath >/dev/null 2>&1; then cygpath -w "$1"; else printf '%s' "$1"; fi
}

compile_checked_in() {
  local tmp
  tmp="$(mktemp -d)"
  trap 'rm -rf "${tmp}"' RETURN
  if command -v javac >/dev/null 2>&1; then
    mkdir -p "${tmp}/classes"
    javac -d "$(to_native "${tmp}/classes")" "$(to_native "${ROOT}/clients/java/src/main/java/io/github/paopaonb666/agentbase/client/AgentBaseClient.java")"
    echo "checked-in Java client compiled"
  else
    echo "javac not found; skip Java client compile" >&2
  fi
  local tsc=""
  for candidate in \
    "${TSC_BIN:-}" \
    "${AGENT_BASE_UI_DIR:-}/node_modules/.bin/tsc" \
    "${ROOT}/../agent-base-ui/node_modules/.bin/tsc" \
    "${ROOT}/clients/typescript/node_modules/.bin/tsc" \
    "$(command -v tsc 2>/dev/null || true)"; do
    if [ -n "${candidate}" ] && [ -x "${candidate}" ]; then
      tsc="${candidate}"
      break
    fi
  done
  if [ -n "${tsc}" ]; then
    "${tsc}" -p "$(to_native "${ROOT}/clients/typescript/tsconfig.json")"
    echo "checked-in TypeScript client typechecked"
  else
    echo "tsc not found; skip TypeScript client typecheck" >&2
  fi
}

if [ "${CHECK_ONLY}" = "--check" ]; then
  compile_checked_in
  exit 0
fi

if command -v openapi-generator-cli >/dev/null 2>&1; then
  mkdir -p "${OUT_JAVA}" "${OUT_TS}"
  openapi-generator-cli generate -i "${SPEC}" -g java -o "${OUT_JAVA}" --additional-properties=library=resttemplate,artifactId=agent-base-client
  openapi-generator-cli generate -i "${SPEC}" -g typescript-fetch -o "${OUT_TS}"
  echo "generated clients in ${OUT_JAVA} and ${OUT_TS}"
else
  echo "openapi-generator-cli not found; using checked-in lightweight SDKs"
  compile_checked_in
fi
