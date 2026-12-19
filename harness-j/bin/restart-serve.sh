#!/bin/bash
# restart-serve.sh —— 重启后台 serve（改完启动脚本/Java 侧后的收尾动作）
#
# 为什么需要这个入口：承载 Agent 会话的那个 serve 进程，正是本脚本要停的目标。
# 从页面里让 Agent 执行它 = 自杀（bin/harness-j-stop.sh 的祖先自检会拦下来，
# 这层保护是对的，别绕过）。所以重启这一步必须在**系统终端**里跑。
#
# 用法：在 iTerm 里执行  ~/soft/ai/harness-j-beta/harness-j/bin/restart-serve.sh
#   工作区固定取 config/harness.conf 的 HARNESS_WORK_DIR，不依赖你在哪个目录敲。
set -uo pipefail
BIN="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CONF="${HARNESS_J_HOME:-$BIN/..}/config/harness.conf"
[ -f "$CONF" ] && { set -a; . "$CONF"; set +a; }
WORK="${HARNESS_WORK_DIR:-$PWD}"

echo "[restart] 停止旧 serve（pid 文件: ${HARNESS_PID_FILE:-$HOME/.harness-j.pid}）"
"$BIN/harness-j-stop.sh" || true

echo "[restart] 在 $WORK 启动新 serve"
cd "$WORK" && "$BIN/harness-j.sh"
echo "[restart] 读日志：harness-j-log.sh ws && harness-j-log.sh 50"
