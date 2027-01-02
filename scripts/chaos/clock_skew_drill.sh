#!/usr/bin/env bash
# P2-2 时钟漂移本地等价演练入口：调用 scripts/chaos/clock_skew_drill.py。
# 真多机/真实 NTP 漂移属 G3 门禁；本脚本不修改系统时钟。
set -euo pipefail
cd "$(dirname "$0")/../.."
exec python scripts/chaos/clock_skew_drill.py "$@"
