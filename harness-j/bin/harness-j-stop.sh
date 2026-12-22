#!/bin/bash
# harness-j-stop.sh —— 停止后台的 harness-j Web 控制台，并清理残留的 JVM 探针进程
#   harness-j-stop.sh                停主服务 + 清理残留 JVM 探针/一次性进程
#   harness-j-stop.sh --probe-only    只清理残留探针，保留 serve（不碰服务树下的活跃子进程）
#   harness-j-stop.sh --force         连服务树内的探针候选一并清理（可能打断并发会话正在跑的工具调用）
#   harness-j-stop.sh --jar           额外删除 runtime 目录下已无进程引用的陈旧 jar 副本
#   harness-j-stop.sh --all           连其它端口上的 harness serve 实例一并停（默认只停 $HARNESS_PORT）
#   harness-j-stop.sh --dry-run       只列出将要杀掉的进程，不实际动手（可与上面任意组合）
#
# 探针进程的三种形态（都会被命中）：
#   1) 挂了 -javaagent:harness-probe-agent-*.jar=mode=probe 的独立 JVM
#   2) 单文件源码模式的一次性验证 JVM：java -cp <harness-cli jar>:<dir> X.java
#      （含 tools-verify / /tmp/rv 这类临时探针目录，以及包裹它们的 bash -c 外壳）
#   3) 以 -cp 引用 harness-cli jar 跑的非 serve JVM（如基准/回归入口）
# 常驻服务本体（-jar harness-cli-*.jar serve <port>）永不被规则 2/3 命中。
#
# 关于"停不掉/停错"的三个已踩事实（本轮加固点）：
#   1) ~/.harness-j.pid 会丢或过时（手工 nohup、kill -9、stop 中途失败），只信 pid 文件就会
#      出现"以为停了、其实旧进程还在用老工作区"。故 serve 识别一律三级兜底。
#   2) 从页面里让 Agent 执行 harness-j-stop.sh，脚本的父进程链就挂在这个 serve 上——
#      照旧逻辑 kill_tree 会把自己的宿主 JVM 连坐带走，表现为该轮静默暴死。必须自检祖先。
#   3) 可能同时存在多个 serve（不同 HARNESS_PORT 起过测试实例），旧代码 head -1 只杀一个。

# HOME 兜底：pid/日志/runtime 副本/临时目录全落在 $HOME 下，而 cron、CI runner、
# 部分 su/sudo 会话里 HOME 是未设置的——那时不是"起不来"，而是静默把日志、
# runtime jar 副本写到 "/.harness/..."（文件系统根部），换环境后才炸且归因极难。
# 这里先补齐（主脚本 set -u 之前、其余脚本取值之前），保证任何调用环境下都有一个可写的家目录。
if [ -z "${HOME:-}" ] || [ "$HOME" = "/" ]; then
  # 退到临时目录下的专属家（而不是 $(pwd)）：起进程的位置十有八九就是工程目录，
  # 拿它当 HOME 会把 pid/日志写进 git 仓库，污染 git status 还被误当成工程产物。
  _HT="${TMPDIR:-/tmp}"; _HT="${_HT%/}"      # TMPDIR 末自带 '/'，不去掉会拼出 //harness-home
  HOME="$_HT/harness-home"
  mkdir -p "$HOME" 2>/dev/null || HOME="$_HT"
  export HOME; unset _HT
fi

PID_FILE="${HARNESS_PID_FILE:-$HOME/.harness-j.pid}"
RUN_DIR="${HARNESS_RUN_DIR:-$HOME/.harness/runtime}"
PORT="${HARNESS_PORT:-48080}"

PROBE_ONLY=0 CLEAN_JAR=0 DRY=0 FORCE=0 ALL=0
for a in "$@"; do
  case "$a" in
    --probe-only|-p) PROBE_ONLY=1 ;;
    --force|-f)      FORCE=1 ;;
    --jar|-j)        CLEAN_JAR=1 ;;
    --dry-run|-n)    DRY=1 ;;
    --all|-a)        ALL=1 ;;
    -h|--help)       sed -n '2,21p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "未知参数: $a（-h 看用法）" >&2; exit 2 ;;
  esac
done

# ---------- 工具函数 ----------

# 绝不能杀的先集齐：自身 + 全部祖先。从页面里让 Agent 执行本脚本时，宿主 serve 就在祖先链上
# （bash ← java），照旧逻辑 kill_tree 会把自己的宿主连坐带走 —— 现象是那一轮静默暴死、
# 页面上"突然没了"，而不是干净地停服。见文件顶部注释 2。
kill_tree() {  # 杀掉目标进程及其子进程（rg / maven / bash 等），自底向上
  local p="$1" c
  for c in $(pgrep -P "$p" 2>/dev/null); do kill_tree "$c"; done
  kill "$p" 2>/dev/null
}

pkill_tree() {  # 同上，SIGKILL
  local p="$1" c
  for c in $(pgrep -P "$p" 2>/dev/null); do pkill_tree "$c"; done
  kill -9 "$p" 2>/dev/null
}

in_tree() {  # in_tree <pid> <root>：pid 是否挂在 root 的进程树下
  local p="$1" root="$2" guard=0
  [ -z "$root" ] && return 1
  while [ -n "$p" ] && [ "$p" != 0 ] && [ "$p" != 1 ] && [ "$guard" -lt 40 ]; do
    [ "$p" = "$root" ] && return 0
    p=$(ps -o ppid= -p "$p" 2>/dev/null | tr -d ' ')
    guard=$((guard + 1))
  done
  return 1
}

# 自身 + 全部祖先进程：绝不能杀，否则调用本脚本的那次工具调用会把自己连坐带走
self_ancestors() {
  local p="$$" out="" guard=0
  while [ -n "$p" ] && [ "$p" != 0 ] && [ "$guard" -lt 40 ]; do
    out="$out $p"
    p=$(ps -o ppid= -p "$p" 2>/dev/null | tr -d ' ')
    guard=$((guard + 1))
  done
  printf '%s' "$out"
}

# 命令行是否属于要清理的探针/一次性 JVM
is_probe_cmd() {
  local c="$1"
  case "$c" in
    # 常驻服务本体：放行（规则 2/3 不得误伤）。
    # 两种启动形态都要认（见 bin/harness-j.sh 的 harness_launch）：
    #   -jar X.jar serve …
    #   -cp X.jar:IM.jar dev.harnessj.cli.Main serve …   （挂了飞书通道实现）
    # 只放行 -jar 会让带 IM 的 serve 落到下面第 3 条规则被当探针杀掉。
    *"-jar "*serve*) return 1 ;;
    *"-cp "*harness-cli*dev.harnessj.cli.Main*serve*) return 1 ;;
    # 形态 1：显式探针 agent
    *harness-probe-agent*mode=probe*) return 0 ;;
  esac
  # 形态 2/3 都必须先摸到 harness 产物或临时探针目录。
  # 临时目录两种写法都认：macOS 的 /tmp 是 /private/tmp 的软链，进程命令行里出现的是
  # 哪一份取决于调用者怎么写的（java 不做软链归一），只匹配 /tmp/rv 会漏掉 /private/tmp/rv。
  case "$c" in
    *harness-cli-*.jar*|*tools-verify*|*/tmp/rv*|*/private/tmp/rv*) ;;
    *) return 1 ;;
  esac
  case "$c" in
    # 单文件源码探针：以 Xxx.java 作为主类参数
    *".java") return 0 ;;
    *".java "*) return 0 ;;
    # -cp 方式跑 harness-cli jar（不是 -jar serve）
    *"-cp "*harness-cli-*.jar*) return 0 ;;
  esac
  return 1
}

# 列出探针候选（含包裹它们的 bash -c 外壳，防止外壳继续 spawn 新 JVM）
# 注：命令替换会开子 shell，被放过的 pid 只能写进 $SKIP_FILE 供调用方提示
probe_candidates() {
  local pid cmd skip sp
  for pid in $(pgrep -f 'java' 2>/dev/null); do
    [ -n "$pid" ] || continue
    case " $PROTECT " in *" $pid "*) continue ;; esac         # 自身/祖先
    case " $SERVE_ALL " in *" $pid "*) continue ;; esac       # 待停的服务本体（可能有多个端口实例）
    # bash -c 里的命令常带换行，先压平再判，避免读 ps 时断行
    cmd=$(ps -ww -o command= -p "$pid" 2>/dev/null | tr '\n\t' '  ')
    [ -n "$cmd" ] || continue
    is_probe_cmd "$cmd" || continue
    # --probe-only 时，服务树内的候选多半是并发会话正在执行的工具调用，默认放过
    skip=0
    for sp in $SERVE_ALL; do
      [ "$PROBE_ONLY" = 1 ] && [ "$FORCE" = 0 ] && in_tree "$pid" "$sp" && { skip=1; break; }
    done
    if [ "$skip" = 1 ]; then echo "$pid" >> "$SKIP_FILE"; continue; fi
    echo "$pid"
  done
}

show_pids() {  # 打印 pid + 命令行摘要，便于人核对
  local p
  for p in $1; do
    printf '  pid %-7s %s\n' "$p" "$(ps -ww -o command= -p "$p" 2>/dev/null | cut -c1-110)"
  done
}

# ---------- 1. 主服务 ----------

# pid 文件只是线索之一：它丢失/过时（手工 nohup、kill -9、上次 stop 中途失败）时，旧逻辑会
# 误判"未在运行"，留下一个占着端口、用着错误工作区的 serve —— 用户以为重启成功了，其实没有。
# 谁在监听 $PORT。首选 lsof；没装 lsof 的极简 Linux（容器镜像常见）回落 ss/netstat，
# 否则本脚本会"看不见"活着的 serve，表现为"以为停了、其实旧进程还占着端口和工作区"。
port_listeners() {
  if command -v lsof >/dev/null 2>&1; then
    lsof -nP -iTCP:"$PORT" -sTCP:LISTEN -t 2>/dev/null
    return 0
  fi
  if command -v ss >/dev/null 2>&1; then
    ss -ltnp 2>/dev/null | grep -E "[:.]$PORT[[:space:]]" | grep -oE 'pid=[0-9]+' | cut -d= -f2 | sort -u
    return 0
  fi
  netstat -ltnp 2>/dev/null | awk -v p="[:.]$PORT\$" '$4 ~ p {split($7,a,"/"); print a[1]}' | sort -u
}

listens_port() {   # 该 pid 是否真的在监听 $PORT
  case " $(port_listeners | tr '\n' ' ') " in *" $1 "*) return 0 ;; *) return 1 ;; esac
}

serve_pids() {
  local p n
  if [ -f "$PID_FILE" ]; then
    p=$(tr -dc '0-9' <"$PID_FILE" 2>/dev/null)
    [ -n "$p" ] && echo "$p"
  fi
  # 端口占用者（命令名校验留给调用方，避免把别的 java 当成 serve）
  for p in $(port_listeners); do echo "$p"; done
  # 全量扫命令行：兼容 `serve 48080` 与 `serve 48080 --dir …`，以及两种启动形态
  # （-jar 与挂了飞书实现 jar 后的 -cp …dev.harnessj.cli.Main，见 bin/harness-j.sh 的 harness_launch）。
  # 默认只接受监听 $PORT 的实例——否则用 HARNESS_PORT=5000 起的测试服务会被顺手杀掉；
  # 要一并清理所有实例用 --all。
  n=$(ps -ww -eo pid=,command= 2>/dev/null \
      | grep -E -- '(-jar|-cp) [^ ]*harness-cli[^ ]*\.jar( [^ ]+)* serve' | awk '{print $1}')
  for p in $n; do
    [ "$ALL" = 1 ] && { echo "$p"; continue; }
    listens_port "$p" && echo "$p"
  done
  return 0
}

proc_cwd() {
  local c=""
  command -v lsof >/dev/null 2>&1 && c=$(lsof -a -p "$1" -d cwd -Fn 2>/dev/null | sed -n 's/^n//p' | head -1)
  [ -z "$c" ] && [ -r "/proc/$1/cwd" ] && c=$(readlink "/proc/$1/cwd" 2>/dev/null)
  printf '%s' "$c"
}

PROTECT=$(self_ancestors)

SERVE_ALL=""      # 可安全停掉的 serve
ANC_SERVE=""      # 命中自身/祖先的 serve：只报告不动手
for p in $(serve_pids | sort -un); do
  kill -0 "$p" 2>/dev/null || continue
  cmd=$(ps -ww -o command= -p "$p" 2>/dev/null | tr '\n\t' '  ')
  # 认两种启动形态（见 bin/harness-j.sh 的 harness_launch）：
  #   -jar …harness-cli….jar serve …
  #   -cp  …harness-cli….jar:…harness-im-feishu…all.jar dev.harnessj.cli.Main serve …
  # 只认 -jar 的话，挂了飞书实现 jar 的 serve 会被这里 continue 跳过 → 停不掉。
  case "$cmd" in
    *"-jar "*harness-cli*serve*) : ;;
    *"-cp "*harness-cli*dev.harnessj.cli.Main*serve*) : ;;
    *) continue ;;
  esac
  # 自身/祖先把门：从页面里让 Agent 执行本脚本时，宿主 serve 就在这个集合里，
  # 杀它＝连坐自杀（那一轮静默暴死）。此时只清探针，不动服务本体。
  case " $PROTECT " in *" $p "*) ANC_SERVE="$ANC_SERVE $p"; continue ;; esac
  SERVE_ALL="$SERVE_ALL $p"
done

# 祖先实例永远只报告不动手（无论是否还有别的实例可停），否则从页面里停服会带走当前这轮对话
if [ -n "$ANC_SERVE" ] && [ "$DRY" != 1 ]; then
  echo "注：pid$ANC_SERVE 是本脚本的祖先（你就跑在这个 serve 里），已跳过不停——" >&2
  echo "    要停它请显式 kill$ANC_SERVE 或从系统终端执行 harness-j-stop.sh" >&2
fi

if [ "$PROBE_ONLY" = 0 ] && [ -n "$SERVE_ALL" ]; then
  if [ "$DRY" = 1 ]; then
    echo "[dry-run] 将停止 harness-j serve:$SERVE_ALL"
  else
    for p in $SERVE_ALL; do
      echo "  停止 pid $p  cwd=$(proc_cwd "$p" 2>/dev/null || echo '?')"
      kill_tree "$p"
    done
    # 等真退出（G1 + 虚拟线程优雅停机可能 >1s），5s 后强制；旧的单次 sleep 循环只等一个 pid
    #
    # 这 20×0.25=5s 与 JVM 侧 FlushDefaults.DEF_EXIT_BUDGET_MS(3s) 是一对<b>耦合常量</b>：
    # 收尾（在途 run 落库 → 封计时现场 → 写退出记录 → 刷/关日志 → WAL 回放进主库）必须在
    # 本窗口内跑完，否则这里的 kill -9 会把 checkpoint 掐在写一半的位置。
    # 约束由 ConstantGuards 的 C-CONST-G 在启动期断言（预算 < 窗口），改这里必须同步改那边。
    # 想确认上次停得干净不干净：看 serve 日志尾部的 "flush scope=process-exit ... steps=" 一行，
    # 出现 skipped-budget/failed 就是被这个窗口卡住了。
    for _ in $(seq 1 20); do
      LEFT=""
      for p in $SERVE_ALL; do kill -0 "$p" 2>/dev/null && LEFT="$LEFT $p"; done
      [ -z "$LEFT" ] && break
      sleep 0.25
    done
    for p in $SERVE_ALL; do
      kill -0 "$p" 2>/dev/null && { pkill_tree "$p"; echo "  pid $p 未响应 SIGTERM，已 SIGKILL"; }
    done
    echo "harness-j 已停止 (pid $(echo $SERVE_ALL | tr ' ' ',' | sed 's/^,//'))"
    # 端口没释放说明还有别的进程占着，先讲明白，别让下一次启动去撞"端口被占用"的谜团
    if [ -n "$(port_listeners)" ]; then
      echo "  注意：端口 $PORT 仍被 $(port_listeners | tr '\n' ' ')占用（非本次停掉的 serve）" >&2
    fi
  fi
  [ "$DRY" = 1 ] || rm -f "$PID_FILE"
elif [ "$PROBE_ONLY" = 0 ]; then
  [ "$DRY" = 1 ] || rm -f "$PID_FILE"
  if [ -n "$ANC_SERVE" ]; then
    echo "harness-j serve 未停止：pid$ANC_SERVE 是本脚本的祖先（你就跑在这个服务里，杀掉会带走当前这轮对话）"
    echo "  确认要停就显式执行：kill$ANC_SERVE   然后 cd <项目目录> && harness-j.sh"
  else
    echo "harness-j serve 未在运行"
  fi
fi

# ---------- 2. 残留 JVM 探针 ----------

SKIP_FILE=$(mktemp -t harness-j-stop) || SKIP_FILE=/tmp/harness-j-stop.skip.$$
PIDS=$(probe_candidates)
SKIPPED=$(sort -u "$SKIP_FILE" 2>/dev/null | tr '\n' ' ')

if [ -n "$PIDS" ]; then
  echo "发现残留 JVM 探针/一次性进程 $(echo $PIDS | wc -w | tr -d ' ') 个:"
  show_pids "$PIDS"
  if [ "$DRY" = 1 ]; then
    echo "[dry-run] 未执行 kill"
  else
    for p in $PIDS; do kill_tree "$p"; done
    : > "$SKIP_FILE"          # 复检会再写一遍，先清空避免叠加
    STILL=""
    for _ in $(seq 1 16); do
      STILL=$(probe_candidates)
      [ -z "$STILL" ] && break
      sleep 0.25
    done
    [ -n "$STILL" ] && for p in $STILL; do pkill_tree "$p"; done
    echo "已清理探针进程: $(echo $PIDS | tr '\n' ' ')"
  fi
else
  echo "无残留 JVM 探针进程"
fi

if [ -n "$SKIPPED" ]; then
  echo "注：另有 $(echo $SKIPPED | wc -w | tr -d ' ') 个探针候选挂在 serve 树内、已放过"
  echo "    （可能是并发会话正在执行的工具调用）；确认要一并清理请用 --force"
  show_pids "$SKIPPED"
fi
rm -f "$SKIP_FILE"

# ---------- 3. 陈旧 runtime jar 副本 ----------

if [ "$CLEAN_JAR" = 1 ] && [ -d "$RUN_DIR" ]; then
  ALIVE=$(ps -ww -eo command= | tr ' ' '\n' | grep -E 'harness-cli-.*\.jar$' | sort -u)
  for f in "$RUN_DIR"/harness-cli-*.jar; do
    [ -e "$f" ] || continue
    base=$(basename "$f")
    case "$ALIVE" in *"$base"*) continue ;; esac
    ps -ww -eo command= | grep -qF "$f" && continue   # 仍被活进程 -cp 引用
    if [ "$DRY" = 1 ]; then
      echo "[dry-run] 将删除陈旧副本: $f"
    else
      rm -f "$f" && echo "已删除无进程引用的陈旧副本: $f"
    fi
  done
fi

exit 0
