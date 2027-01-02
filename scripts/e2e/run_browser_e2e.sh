#!/usr/bin/env bash
# 浏览器 E2E 入口（需 Playwright/Chromium 已安装；未安装时明确失败而非静默通过）。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
UI_DIR="${AGENT_BASE_UI_DIR:-/d/agent-base-ui}"
if [ ! -d "${UI_DIR}" ]; then
  echo "agent-base-ui not found: ${UI_DIR}" >&2
  exit 2
fi
if [ ! -d "${UI_DIR}/node_modules/@playwright/test" ]; then
  echo "Playwright not installed in ${UI_DIR}; run pnpm add -D @playwright/test && pnpm exec playwright install chromium" >&2
  exit 2
fi
cd "${UI_DIR}"
if grep -q '"test:e2e"' package.json; then
  pnpm test:e2e
else
  pnpm exec playwright test --config=test/e2e/playwright.config.ts
fi
