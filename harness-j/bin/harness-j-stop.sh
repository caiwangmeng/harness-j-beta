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
#
# 关于"事后查不出上次是怎么停的"：process_exit 事件原本只有被停的 JVM 自己写
# （cli/FlushSinks）。走到 kill -9 时那个进程已死透、不会写任何东西，于是翻库看到
# "没有退出记录"时分不清是①优雅停但报告留在 -wal 里，还是②强杀把收尾掐在写一半——
# ②还得去查 -wal 残留与"有 tool_use 无 tool_result"的未终态 part，处置完全不同。
# 所以下手 SIGKILL 之前，脚本先替它补一条 degraded=true 的记录（见 record_exit）。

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
# 工作区的显式声明（bin/harness-j.sh 与 config/harness.conf 都导出了它）。强杀补记 process_exit
# 时要靠它兜第一跳：lsof 偶发失败/权限不足，而工作区算错一个目录的代价是"退出记录写进另一个库"——
# 本机光 harness.db 就有 5 份（见 Harness运行时输入与产物清单.md §4.5）。
WORK_DIR_HINT="${HARNESS_WORK_DIR:-${HARNESS_WORKSPACE:-}}"

PROBE_ONLY=0 CLEAN_JAR=0 DRY=0 FORCE=0 ALL=0
for a in "$@"; do
  case "$a" in
    --probe-only|-p) PROBE_ONLY=1 ;;
    --force|-f)      FORCE=1 ;;
    --jar|-j)        CLEAN_JAR=1 ;;
    --dry-run|-n)    DRY=1 ;;
    --all|-a)        ALL=1 ;;
    # 帮助文本=文件头注释区间。新增注释段落必须把上界一起推过去，否则写了一大段用法说明却 -h 看不见
    # （原上界 21 就正好把"三个已踩事实"的第 3 条截掉过）。
    -h|--help)       sed -n '2,28p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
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

# ---------- 退出记录（process_exit）的脚本侧兜底 ----------
# 为什么要这一节：event 表里那条 process_exit 是**被停的 JVM 自己**写的（cli/FlushSinks.reportExit，
# 由 FlushCoordinator 的 PHASE_REPORT 触发）。走到 kill -9 时那个进程已被掐死，
# 要么它压根没来得及写，要么写了但后续 pending 步骤（checkpoint / 关流）没跑完。
# 于是事后翻库会出现两种现象相同、成因完全不同的情况：
#   ① 优雅停机但报告落在 checkpoint 之前 → 记录在 -wal 里，重启读库看不到；
#   ② 强杀 → 收尾被掐在写一半的位置，在途 run / 观测现场 / WAL 都可能丢。
# 二者处置方式不同（② 还得去查 -wal 残留与"有 tool_use 无 tool_result"的未终态 part），
# 只靠 serve 日志尾部那句 "flush scope=process-exit ... steps=" 不够——那一行本身就可能被 kill -9 吞掉。
# 所以下手强杀<b>之前</b>，脚本替它补一条 degraded=true 的记录，把"是谁、在什么时候、
# 等了多久之后动用 SIGKILL"钉进库本体的时间线里（库是唯一的长期现场，日志会被轮转）。
#
# 字段形状与 FlushSinks 对齐（scope/at/totalMs/degraded/steps/pending/pid），
# 但<b>刻意不带</b> logTails：那是 JVM 自己日志缓冲的读数，脚本读不到也不该编。
# 用 source=stop-script 显式标记"外人代笔"——否则事后按 degraded 统计强杀率时，
# 会把"脚本断言被强杀"和"JVM 自述收尾有失败"混成一类，而这两者对数据完整性的含义并不相同。
#
# ⚠ 跨语言耦合（CR 1.8 第 4 条同一口径）：下面 SQL 里的 `__process__` / `process_exit`
#   两个字面量 = harness-common 的 FlushDefaults.PROCESS_SCOPE / EV_PROCESS_EXIT。
#   改 Java 侧常量而没同步这里，脚本会静默查不到行（退化成"每次都报 无自述记录"），
#   而"没有记录"恰好就是本功能要排查的那个症状 —— 同形误判最难归因，故由
#   StopExitRecordTest 在构建期解析源码钉住两侧一致。
EV_SCOPE="__process__"          # ← FlushDefaults.PROCESS_SCOPE
EV_TYPE="process_exit"          # ← FlushDefaults.EV_PROCESS_EXIT
EV_SOURCE="stop-script"         # 本脚本代笔的记录标记（JVM 自述的记录没有这个字段）
STOP_WAIT_MS=0                  # SIGTERM 到"确认还没退出"的实测耗时，写进记录的 totalMs

now_ms() {   # epoch 毫秒。BSD date（macOS）没有 %N，而 GNU 的 %3N 在 BSD 上会漏出字面量（实测得到
             # "17979238893N"）；那种脏值参与 $(( )) 运算会直接炸，所以每级回落都要自检是纯数字，
             # 宁可退化到秒精度×1000，也不能吐出非数字。
  local g
  g=$(date +%s%3N 2>/dev/null)
  case "$g" in (*[!0-9]*|"") : ;; (*) printf '%s' "$g"; return ;; esac
  if [ -n "${EPOCHREALTIME:-}" ]; then            # bash 5+：形如 1797923889.978000
    printf '%s000' "${EPOCHREALTIME%.*}"; return
  fi
  command -v python3 >/dev/null 2>&1 \
    && { g=$(python3 -c 'import time;print(int(time.time()*1000))' 2>/dev/null); case "$g" in (*[!0-9]*|"") : ;; (*) printf '%s' "$g"; return ;; esac; }
  printf '%s000' "$(date +%s)"
}

# 从命令行里抠 --dir/-d 的取值。装配层 Assemble.build 里 o.dir 的优先级<b>高于</b>进程 cwd
# （`cd /elsewhere && java -jar … serve --dir /ws` 时库在 /ws），所以这一跳必须排在 cwd 前面。
# 已知极限：路径含空格时 ps 输出无法可靠分词，此时会拿错值 —— 但后续有 `[ -f …/harness.db ]`
# 验真兜底，最坏退化到下一跳，不会把记录写进莫名其妙的库。
proc_dir_arg() {
  local c tok prev=""
  c=$(ps -ww -o command= -p "$1" 2>/dev/null | tr '\n\t' '  ')
  [ -n "$c" ] || return 1
  tok=$(printf '%s' "$c" | tr ' ' '\n' | sed -n 's/^--dir=//p' | head -1)
  [ -n "$tok" ] && { printf '%s' "$tok"; return 0; }
  for tok in $c; do
    case "$prev" in --dir|-d|--workdir|--work-dir) printf '%s' "$tok"; return 0 ;; esac
    prev="$tok"
  done
  return 1
}

# 定位某个 pid 的会话库 = <工作区>/.harness/harness.db。工作区按三级找，取第一个<b>真有库</b>的：
#   1) 命令行 --dir/-d（装配层认的就是它，优先级最高）；
#   2) 进程真实 cwd（bin/harness-j.sh 用"cd 工作区 + --dir 同值"启动，两者通常一致），
#      取法与 bin/harness-j-log.sh 的 serve_pid→lsof cwd 同源；
#   3) $HARNESS_WORK_DIR 环境变量（lsof 缺失/权限不足时的兜底）。
# 顺序不能反：环境变量说的是"启动本实例时声明的工作区"，同机并存多个 serve 时对被杀的那个 pid
# 未必成立 —— 而写错库比不写更糟（本机光 harness.db 就有 5 份，见产物清单 §4.5）。
db_for_pid() {
  local p="$1" cand
  for cand in "$(proc_dir_arg "$p")" "$(proc_cwd "$p")" "$WORK_DIR_HINT"; do
    case "$cand" in ""|"/") continue ;; esac
    case "$cand" in "~"|"~/"*) cand="${HOME}${cand:1}" ;; esac
    cand="${cand%/}"
    [ -f "$cand/.harness/harness.db" ] && { printf '%s' "$cand/.harness/harness.db"; return 0; }
  done
  return 1
}

# 跑一条只读 SQL。等锁用 sqlite3 的<b>点命令</b> `.timeout`，不是 `PRAGMA busy_timeout=`：
# 实测后者会把设定值原样回显一行（stdout 变成 "1200\n<查询结果>"），把按位置取的 awk 全部错位 ——
# 于是"已经代笔过"会被读成别的值，幂等判定与自述判定同时失效，且失效方式是静默多写记录。
# 也不用 sqlite3 -cmd（较新 CLI 才稳），点命令是 sqlite3 最古老的一档写法，各版本都认。
ev_query() {   # ev_query <库> <SQL>；sqlite3 缺失/库异常一律返回非 0 + 空输出
  command -v sqlite3 >/dev/null 2>&1 || return 1
  sqlite3 "$1" ".timeout 1200" "$2" 2>/dev/null
}

need_num() {   # need_num <值> <兜底>：脏值参与 $(( )) 会让脚本炸在半路，取不到就退回标称值
  case "$1" in (*[!0-9]*|"") printf '%s' "$2" ;; (*) printf '%s' "$1" ;; esac
}

# 秒（可以带小数）换算成毫秒，不依赖 awk/perl/python —— 本脚本被 cron/CI/极简容器调用时
# 这些外部工具未必在。取不到数字就原样回显第三个参数兜底。
_ms_from_s() {
  local s="${1:-$3}" whole frac
  case "$s" in (*.*) whole="${s%%.*}"; frac="${s#*.}" ;; (*) whole="$s"; frac="" ;; esac
  whole=$(printf '%s' "$whole" | tr -dc '0-9')
  frac=$(printf '%s' "$frac" | tr -dc '0-9')
  [ -n "$whole" ] || { printf '%s' "${3:-250}"; return; }
  case "$frac" in
    "") printf '%s000' "$whole" ;;
    ?)  printf '%s00' "$whole$frac" ;;
    ??) printf '%s0' "$whole$frac" ;;
    *)  printf '%s' "$whole${frac:0:3}" ;;
  esac
}

# 写之前先查清三件事（合成一条 SQL，一次 sqlite 冷启动搞定）。两个必须绕开的 SQL 陷阱：
#   1) event 表里的 payload 不保证合法 JSON（历史上手写过、也挨着别的 type 的行），而 SQLite 对
#      畸形 JSON 调 json_extract 是<b>报错</b>而非返回 NULL —— 一条坏行就让整条查询空手而归，
#      静默退化成"查不到自述记录"，恰好冒充本功能要报的症状。故取值一律包在
#      `case when json_valid(...)` 里（CASE 只求命中分支，比依赖 WHERE 的 AND 短路可靠）。
#   2) 三值逻辑：JVM 自述的记录<b>没有</b> source 键，`src<>'stop-script'` 会得到 NULL 而不是 true，
#      于是所有自述行被过滤掉、反而把脚本自己写的行当成"自述"—— 判重与自述判定双双反向。
#      必须 ifnull 成显式哨兵再比。（此坑由实弹测试抓到，别改回裸 <>）
probe_exit_rows() {   # probe_exit_rows <库> <pid> <窗口起点ms> → "<已代笔0/1> <最近自述ts> <自述degraded>"
  local db="$1" p="$2" t0="$3" out
  out=$(ev_query "$db" "with e as (
      select seq,ts,
        case when json_valid(payload) then json_extract(payload,'\$.source') else '<坏json>' end src,
        case when json_valid(payload) then json_extract(payload,'\$.pid') end jpid,
        -- SQLite 的 json_extract 把 JSON 布尔取成 0/1 整数（不是 true/false 字面量），
        -- 这里显式还原成文本：否则脚本会把\"自述 degraded=false\"读成\"0\"再原样写进代笔记录，
        -- 同一个 degraded 字段在两类记录里就变成 布尔 / 字符串 两种类型（构建期测试抓到的正是这个）。
        case when not json_valid(payload) then '<坏json>'
             else case json_extract(payload,'\$.degraded')
                    when 1 then 'true' when 0 then 'false'
                    else ifnull('' || json_extract(payload,'\$.degraded'),'<无字段>') end
        end deg
      from event where session_id='$EV_SCOPE' and type='$EV_TYPE'),
    self_ as (select * from e where ifnull(src,'<无键>')<>'$EV_SOURCE')
    select (select count(*)>0 from e where src='$EV_SOURCE' and jpid=$p and ts>=$t0),
           (select ifnull(max(ts),0) from self_),
           (select deg from self_ order by seq desc limit 1);") || return 1
  [ -n "$out" ] || return 1
  printf '%s' "$out" | tr '|' ' '
}

# record_exit <pid> <发SIGTERM的时刻ms>：代笔一条 degraded=true 的退出记录。
# 返回 0 = 已落库（或本轮已落过），非 0 = 没能落库；无论哪种都不阻断停服，强杀照做。
record_exit() {
  local p="$1" t0="$2" db flags dup self_ts self_deg payload
  db=$(db_for_pid "$p") || {
    echo "  ⚠ pid $p 未定位到会话库（进程 cwd 读不到或库不存在），强杀记录未落库" >&2; return 1; }
  flags=$(probe_exit_rows "$db" "$p" "$t0") || flags="0 0 unknown"
  dup=$(printf '%s' "$flags" | awk '{print $1}')
  self_ts=$(printf '%s' "$flags" | awk '{print $2}')
  self_deg=$(printf '%s' "$flags" | awk '{print $3}')
  [ "$dup" = 1 ] && { echo "  pid $p 本轮已补记过 process_exit，跳过重复写入"; return 0; }
  # 窗口内已有自述记录（JVM 跑到了 REPORT，只是后面 pending 几步没做完/进程没退出）。
  # 这里<b>仍然代笔</b>，理由是本功能的契约是"动用 SIGKILL 就在库里留一条痕迹"：
  # 自述记录很可能写着 degraded=false（flush 步骤确实都成功了，只是线程卡住没让进程退出），
  # 若跳过不写，事后翻库看到的就是"一次干净的优雅停机"—— 那是<b>主动撒谎</b>，
  # 比多出一行记录糟糕得多（漏报正是本需求要消灭的那类无法归因）。
  # 两行不会混淆：代笔行带 source=stop-script，统计优雅停机时按 ifnull(source,'jvm')<>'stop-script' 排除即可。
  local override=""
  if [ "${self_ts:-0}" -ge "$t0" ] 2>/dev/null; then
    # degraded 的类型要跟自述记录里那个字段<b>保持一致</b>（布尔就写布尔，别统一成字符串）：
    # 读库的人按 json_extract(payload,'$.degraded')=1 过滤强杀记录，字符串 "true" 是匹配不上的。
    local dv; dv=$(printf '%s' "$self_deg" | tr -d '"')
    case "$dv" in true|false) dv="$dv" ;; (*) dv="\"$dv\"" ;; esac
    override=",\"overrideOfSelfReport\":{\"ts\":$(need_num "$self_ts" 0),\"degraded\":$dv}"
    echo "  pid $p 在窗口内已自述 process_exit(degraded=$self_deg) 却仍未退出，代笔记录会标注为强杀" >&2
  fi
  # payload 全是本脚本自己拼的（pid / 毫秒 / 固定串），不含单引号，无需转义
  payload='{"scope":"'$EV_SCOPE'|process-exit","at":'$t0',"totalMs":'$STOP_WAIT_MS',"degraded":true'
  payload="$payload,\"steps\":{\"stop-sigterm\":{\"status\":\"failed\",\"ms\":$STOP_WAIT_MS,\"error\":\"sigterm-ignored\"}}"
  # pending 抄 FlushCoordinator 在 REPORT 之后还剩哪几步。这里连"自述记录到底写没写进主库"都不确定
  # （库可能留半截 -wal），所以保守把 report 也列进去：宁可高估丢失面，也别让人以为数据齐了。
  payload="$payload,\"pending\":[\"report\",\"wal-checkpoint\",\"log-close\"]"
  payload="$payload,\"pid\":$p,\"signal\":\"SIGKILL\",\"source\":\"$EV_SOURCE\"$override"
  payload="$payload,\"note\":\"bin/harness-j-stop.sh 代笔：该进程未响应 SIGTERM，数据可能不完整\"}"
  if sqlite3 "$db" ".timeout 3000" \
      "insert into event(session_id,type,payload,ts) values('$EV_SCOPE','$EV_TYPE','$payload',$(now_ms));" 2>/dev/null; then
    echo "  已补写 process_exit(degraded=true,source=$EV_SOURCE) → $db" >&2
    return 0
  fi
  echo "  ⚠ process_exit 补写失败（sqlite3 不可用或库被写占）" >&2
  return 1
}

# ---------- 可测试缝 ----------
# HARNESS_STOP_LIB=1 时只装函数、不动任何进程，让构建期测试能直接 source 本文件调用
# record_exit 校验落库形状（合法 JSON、degraded、幂等）。没有这道闸，测试就只能整跑一遍脚本 ——
# 而整跑会执行 probe_candidates 的全量 java 扫描，把并发会话正在跑的工具子进程一起带走，
# 等于在 mvn test 里埋一个"随机打断别人会话"的炸弹。函数定义本身无副作用，可以安全提前返回。
if [ "${HARNESS_STOP_LIB:-}" = 1 ]; then return 0 2>/dev/null || exit 0; fi

# ---------- 主服务 ----------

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
    # 窗口起点必须打在发 SIGTERM <之前>：下面那条强杀记录里的 totalMs 语义是
    # "该进程从收到 TERM 到被 KILL 一共扛了多久"，从 sleep 循环起算会少掉 kill_tree 那段
    # （多实例时它是逐个 fork 杀的，量级不小）。
    STOP_T0=$(need_num "$(now_ms)" 0)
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
    #
    # 轮数与步长同时决定下面那条强杀记录里的 totalMs：窗口是"推算"还是"实测"差别很大——
    # kill_tree 本身的 fork、以及每轮 ps/kill 的耗时都算在被停进程的头上。所以记时间戳做差，
    # 别写死 5000：哪天窗口改成 8s 而记录还说 5s，读库的人会按 5s 推断"JVM 明明有余量却没写完"，
    # 把脚本侧的窗口调小误判成服务侧的 bug。
    STOP_T0=$(need_num "$(now_ms)" 0)
    # 步长只写一处秒数，毫秒值由它算出来：两个常量并排放着，迟早有人改一个忘一个，
    # 而"窗口标称 5000ms、实测只等 20×0.5=10s"这种漂移会直接让强杀记录的 totalMs 说谎。
    STOP_TICK_S=0.25
    STOP_TICKS=20
    STOP_TICK_MS=$(_ms_from_s "$STOP_TICK_S")
    for _ in $(seq 1 $STOP_TICKS); do
      LEFT=""
      for p in $SERVE_ALL; do kill -0 "$p" 2>/dev/null && LEFT="$LEFT $p"; done
      [ -z "$LEFT" ] && break
      sleep "$STOP_TICK_S"
    done
    for p in $SERVE_ALL; do
      kill -0 "$p" 2>/dev/null || continue
      STOP_WAIT_MS=0            # 每个 pid 单独算：别把上一个实例的等待时长带进本条记录
      if [ "$STOP_T0" = 0 ]; then
        # 毫秒取值器全挂（连 date 都不给）：此时窗口起点未知，判重条件 ts>=t0 会恒真而让
        # 本功能把"历史上任一条代笔记录"当成本轮已写过 → 永久静默失明。宁可明说写不了，
        # 也不要留一条 at=0 / totalMs=1.7万亿 的假记录去误导事后归因。
        echo "  ⚠ 取不到毫秒时间戳，pid $p 的强杀记录未落库（避免写入失真的窗口起点）" >&2
      else
        STOP_WAIT_MS=$(need_num "$(( $(need_num "$(now_ms)" 0) - STOP_T0 ))" $((STOP_TICKS * STOP_TICK_MS)))
        [ "$STOP_WAIT_MS" -ge 0 ] 2>/dev/null || STOP_WAIT_MS=$((STOP_TICKS * STOP_TICK_MS))
        # 先留痕再下手：顺序反过来有个填不平的洞 —— pkill_tree 之后进程已不存在，
        # db_for_pid 取不到 cwd/--dir，这条记录根本写不进去。写记录只是几次 sqlite 调用（毫秒级），
        # 不会把强杀推迟到危及数据的程度；真写失败也只降级成一句告警，不拦 kill -9。
        record_exit "$p" "$STOP_T0" || true
      fi
      pkill_tree "$p"
      echo "  pid $p 未响应 SIGTERM（等待 ${STOP_WAIT_MS}ms 后升级），已 SIGKILL"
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
