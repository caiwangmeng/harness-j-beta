#!/bin/bash
# harness-j-restart.sh —— 重启后台 serve（改完启动脚本/Java 侧后的收尾动作）
#
# 原名 restart-serve.sh，2026-12-22 起与同目录其余脚本统一 harness-j- 前缀
# （harness-j.sh / harness-j-stop.sh / harness-j-log.sh），PATH 里靠前缀才好补全。
# 旧名无别名/软链兜底，改动处已全仓同步（见 可移植性改造-20261221.md 等文档）。
#
# 为什么需要这个入口：承载 Agent 会话的那个 serve 进程，正是本脚本要停的目标。
# 从页面里让 Agent 执行它 = 自杀（bin/harness-j-stop.sh 的祖先自检会拦下来，
# 这层保护是对的，别绕过）。所以重启这一步必须在**系统终端**里跑。
#
# 用法（路径由脚本自身位置决定，装在哪都能跑；下面三种等价。示例一律用 $HOME
# 拼，别把 /Users/xxx 写进脚本或文档——换机器/换用户名即失效）：
#   "$HOME/soft/ai/harness-j-beta/harness-j/bin/harness-j-restart.sh"
#   harness-j/bin/harness-j-restart.sh          # 从仓库根相对敲
#   harness-j-restart.sh                        # $HARNESS_J_HOME/bin 已进 PATH（harness-j.sh 会自注册）
#   工作区取 config/harness.conf 的 HARNESS_WORK_DIR，不依赖你在哪个目录敲。
set -uo pipefail
# HOME 兜底（与 bin/harness-j.sh 同口径）：本脚本用 $HOME 指 pid 文件，
# 而 set -u 下 cron/CI 里未设置的 HOME 会让脚本直接退出。
if [ -z "${HOME:-}" ] || [ "$HOME" = "/" ]; then
  _HT="${TMPDIR:-/tmp}"; _HT="${_HT%/}"      # TMPDIR 末自带 '/'，不去掉会拼出 //harness-home
  HOME="$_HT/harness-home"
  mkdir -p "$HOME" 2>/dev/null || HOME="$_HT"
  export HOME; unset _HT
fi
BIN="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
# 与 bin/harness-j.sh 同口径：先推出工程根/仓库根，再 source conf
# （conf 里可能写 $HARNESS_REPO_ROOT，缺了它会被 source 成空串）。
export HARNESS_J_HOME="${HARNESS_J_HOME:-$(cd "$BIN/.." && pwd -P)}"
export HARNESS_REPO_ROOT="${HARNESS_REPO_ROOT:-$(cd "$HARNESS_J_HOME/.." && pwd -P)}"
CONF="${HARNESS_J_HOME}/config/harness.conf"
[ -f "$CONF" ] && { set -a; . "$CONF"; set +a; }
WORK="${HARNESS_WORK_DIR:-$PWD}"
case "$WORK" in "~"|"~/"*) WORK="$HOME${WORK:1}" ;; esac
WORK="$(cd "$WORK" 2>/dev/null && pwd -P)" || { echo "[restart] 工作区不存在：${HARNESS_WORK_DIR:-}" >&2; exit 2; }

echo "[restart] 停止旧 serve（pid 文件: ${HARNESS_PID_FILE:-$HOME/.harness-j.pid}）"
"$BIN/harness-j-stop.sh" || true

echo "[restart] 在 $WORK 启动新 serve"
cd "$WORK" && "$BIN/harness-j.sh"
echo "[restart] 读日志：harness-j-log.sh ws && harness-j-log.sh 50"
