#!/bin/bash
# harness-j-log.sh —— 查看 harness-j 运行日志
#   harness-j-log.sh [行数]     看结构化日志尾部（带时间戳，默认 50）＝ log4j2 滚动文件
#   harness-j-log.sh follow     实时跟踪结构化日志
#   harness-j-log.sh raw [n]    看 serve 的 stderr 落盘副本（未剥离 ANSI 的那份）
#   harness-j-log.sh render[n]  看 stdout 渲染流（token 碎片，排 UI 问题时才用）
#   harness-j-log.sh sessions   列会话运行日志（RunLog 落的 harness-<sid>.log）+ 最新 3 份
#   harness-j-log.sh sess [sid] 直接 tail 某会话（缺 sid 就 tail 最新那份）
#   harness-j-log.sh db [n]     查会话事件表（SQLite event 表，默认 20 条）
#   harness-j-log.sh exit [n]   历次停服体检：每次退出是"优雅停完"还是"被 SIGKILL 掐掉"（含代笔标记）
#   harness-j-log.sh trace      最近 3 个 trace 文件
#   harness-j-log.sh gc [n]     看 JVM GC 日志尾部（默认 30 行，含堆回落）
#   harness-j-log.sh probe [n]  看进程自述（harness-probe-agent）：心跳/告警 + 最新体征快照 JSON
#   harness-j-log.sh crash      看 JVM 崩溃现场：hs_err / heap dump（大小与时间，最新的尾部 40 行）
#   harness-j-log.sh ws         当前判定的工作区/数据目录/pid（排查"会话目录为什么不对"先跑这个）
#   harness-j-log.sh jfr        JFR 录像概览（serve.jfr 还没落 chunk 且进程活着时，自动 jcmd JFR.dump 截一段）
#
# 为什么结构化日志优先：历史上 stdout 渲染流与 stderr 混写一份 ~/.harness-j.log，ANSI 碎片占掉
# 99% 的行数（实测 36MB/29.7 万行里只有 2361 行带时间戳），"翻半天看不到日志"就是这么来的。
# 现在三条流各自落盘，本命令默认给你能 grep 的那份。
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

LOG="${HARNESS_LOG_TARGET:-$HOME/.harness-j/harness.log}"
RAW_LOG="${HARNESS_LOG_FILE:-$HOME/.harness-j.stderr.log}"
RENDER_LOG="${HARNESS_RENDER_LOG:-$HOME/.harness-j.render.log}"
# RunLog 的会话日志跟着 -Djava.io.tmpdir 走（见 cli/RunLog.java），必须与 jvm-opts.sh 同源，
# 否则这里翻的是另一个目录 —— 旧默认 $TMPDIR/harness/logs 里还留着不走脚本启动时的孤儿文件。
SESS_DIR="${HARNESS_TMP_DIR:-$HOME/.harness/tmp}/harness/logs"
SESS_DIR_ALT="${TMPDIR:-/tmp}"; SESS_DIR_ALT="${SESS_DIR_ALT%/}/harness/logs"
PIDF="${HARNESS_PID_FILE:-$HOME/.harness-j.pid}"
PORT="${HARNESS_PORT:-48080}"
GCLOG_DIR="${HARNESS_LOG_DIR:-$HOME/.harness/logs}"
PROBE_DIR="${HARNESS_PROBE_DIR:-$GCLOG_DIR}"

# ---------- 工作区探测（须与 bin/harness-j.sh 同源，否则 db/trace 翻的是另一个库）----------
# 顺序：HARNESS_WORK_DIR > HARNESS_WORKSPACE(旧名) > 运行中 serve 的真实 cwd > $PWD。
# 第 3 级是关键：serve 的 .harness 落在它自己的 cwd，人在别的目录敲 `harness-j-log.sh db`
# 就会看到"库不存在"，或者翻到几周前的旧库并据此误判工作目录（实测踩过）。
# 谁在监听 $PORT：lsof 优先，没装 lsof 的极简 Linux 回落 ss/netstat。
# 少了这层回落，本命令在容器里会"看不见"活着的 serve，ws 子命令报的 cwd 就成了空。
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

serve_pid() {
  local p=""
  if [ -f "$PIDF" ]; then p=$(tr -dc '0-9' <"$PIDF" 2>/dev/null); fi
  [ -n "$p" ] && kill -0 "$p" 2>/dev/null || p=""
  [ -z "$p" ] && p=$(port_listeners | head -1)
  [ -z "$p" ] && p=$(ps -ww -eo pid=,command= 2>/dev/null \
      | grep -E -- '(-jar|-cp) [^ ]*harness-cli[^ ]*\.jar( [^ ]+)* serve' | awk '{print $1; exit}')
  printf '%s' "$p"
}

# 文件 mtime：BSD(stat -f) 与 GNU(stat -c) 语法不同，两种都试，取不到就报"未知"。
file_mtime() {
  local t
  t=$(stat -f '%Sm' -t '%Y-%m-%d %H:%M:%S' "$1" 2>/dev/null) && [ -n "$t" ] && { printf '%s' "$t"; return; }
  t=$(stat -c '%y' "$1" 2>/dev/null | cut -c1-19) && [ -n "$t" ] && { printf '%s' "$t"; return; }
  printf '未知'
}

phys() {   # 归一到物理路径：macOS 下 /tmp→/private/tmp，JVM user.dir 与 lsof 都报物理路径，
           # 不归一会和工作区字符串比出"不一致"的假告警
  [ -d "$1" ] && (cd "$1" 2>/dev/null && pwd -P) || printf '%s' "$1"
}

SERVE_CWD=""
SPID=$(serve_pid)
if [ -n "$SPID" ]; then
  command -v lsof >/dev/null 2>&1 && SERVE_CWD=$(lsof -a -p "$SPID" -d cwd -Fn 2>/dev/null | sed -n 's/^n//p' | head -1)
  [ -z "$SERVE_CWD" ] && [ -r "/proc/$SPID/cwd" ] && SERVE_CWD=$(readlink "/proc/$SPID/cwd" 2>/dev/null)
fi

# ---------- 日志落点：优先信运行中进程的真实 JVM 参数 ----------
# 本命令不会 source config/harness.conf，而 conf 能改 HARNESS_TMP_DIR / HARNESS_LOG_TARGET；
# 光按默认值猜路径，就会去翻一个空目录（这个坑本身正是本次排障的主题）。pid 在手时
# 直接读它的 -D，是唯一与进程实况一致的说法。
if [ -n "$SPID" ]; then
  _PS=$(ps -ww -p "$SPID" -o command= 2>/dev/null)
  _t=$(printf '%s' "$_PS" | tr ' ' '\n' | sed -n 's/^-Dharness\.log\.file=//p' | head -1)
  [ -n "$_t" ] && LOG="$_t"
  # 会话目录跟着 -Djava.io.tmpdir 走（RunLog 读的就是它），不是本脚本的默认值。
  _t=$(printf '%s' "$_PS" | tr ' ' '\n' | sed -n 's/^-Djava\.io\.tmpdir=//p' | head -1)
  [ -n "$_t" ] && SESS_DIR="$_t/harness/logs"
  unset _t _PS
fi

WS="${HARNESS_WORK_DIR:-${HARNESS_WORKSPACE:-}}"
WS_FROM="HARNESS_WORK_DIR/HARNESS_WORKSPACE"
if [ -z "$WS" ]; then
  WS="$SERVE_CWD"
  WS_FROM="运行中的 serve (pid ${SPID:-无}) 的 cwd"
  [ -n "$WS" ] && echo "# 工作区取自运行中的 serve (pid $SPID): $WS" >&2
fi
if [ -z "$WS" ]; then WS="$PWD"; WS_FROM="当前目录 \$PWD（serve 未运行）"; fi
WS=$(phys "$WS")
DB="$WS/.harness/harness.db"

jdk_bindir() {   # 必须是带 jfr/jcmd 的 JDK 21+：本机 JAVA_HOME 常指 1.8，所以先看工具在不在，再走 resolve-jdk
  [ -x "${JAVA_HOME:-}/bin/jfr" ] && { printf '%s' "$JAVA_HOME/bin"; return 0; }
  local home="${HARNESS_J_HOME:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)}"
  if [ -f "$home/bin/resolve-jdk.sh" ]; then
    local d
    d=$( . "$home/bin/resolve-jdk.sh" >/dev/null 2>&1
         [ -n "${JAVA_BIN:-}" ] && dirname "$JAVA_BIN" ) 2>/dev/null
    [ -n "$d" ] && [ -x "$d/jfr" ] && { printf '%s' "$d"; return 0; }
  fi
  command -v jfr >/dev/null 2>&1 && { command -v jfr | sed 's|/jfr$||'; return 0; }
  return 0
}

# 文件还没生成时（多为 serve 尚未按新脚本重启过）给出可执行的下一步，而不是静默空输出——
# "翻半天看不到日志"最怕的就是被一句空返回打发掉。
_show() {   # $1=路径 $2=说明 $3=行数
  if [ -f "$1" ]; then tail -"${3:-50}" "$1"; return; fi
  echo "无${2}: $1（serve 按新脚本重启后才会生成）"
  [ -f "$HOME/.harness-j.log" ] && echo "  改造前的混写全量镜像仍在 ~/.harness-j.log，取结构化行：" \
    && echo "    grep -E '^20[0-9]{2}-' ~/.harness-j.log | tail -${3:-50}"
}
case "${1:-50}" in
  follow|f) if [ -f "$LOG" ]; then tail -f "$LOG"; else _show "$LOG" "结构化日志" 50; fi ;;
  raw)      _show "$RAW_LOG" "stderr 副本" "${2:-50}" ;;
  render)   _show "$RENDER_LOG" "渲染流" "${2:-50}" ;;
  sessions|sess|s)
       # 主目录空而备目录有货，说明这次进程没走 bin/harness-j.sh（IDE/裸 java -jar/e2e），
       # 那 -Djava.io.tmpdir 未注入，RunLog 落到了 JDK 默认临时目录 —— 两种都要能翻到。
       if [ ! -d "$SESS_DIR" ] && [ -d "$SESS_DIR_ALT" ]; then SESS_DIR="$SESS_DIR_ALT"; fi
       if [ ! -d "$SESS_DIR" ]; then
         echo "无会话日志目录: $SESS_DIR"; echo "  也没找到备目录 $SESS_DIR_ALT"
         echo "  会话日志由 cli/RunLog.java 写，落点＝<java.io.tmpdir>/harness/logs"
         exit 1
       fi
       if [ "${1:-}" = "sess" ] || [ "${1:-}" = "s" ]; then
         F="${2:-$(ls -t "$SESS_DIR"/harness-web-*.log "$SESS_DIR"/harness-cli-*.log 2>/dev/null | head -1)}"
         [ -n "$F" ] && [ ! -f "$F" ] && F="$SESS_DIR/harness-$F.log"
         if [ -n "$F" ] && [ -f "$F" ]; then echo "# $F  ($(wc -l <"$F" | tr -dc '0-9') 行)"; tail -"${3:-60}" "$F"
         else echo "找不到会话文件: ${F:-无}（harness-j-log.sh sessions 看有哪些）"; fi
         exit 0
       fi
       echo "# $SESS_DIR"
       # ls -lt 列：$5=字节 $6=月 $7=日 $8=时刻 $9=路径。漏掉 $8 就只剩日期，看不出"几分钟前还在写"。
       ls -lt "$SESS_DIR"/harness-*.log 2>/dev/null | head -"${2:-12}" \
         | awk '{printf "  %8s  %s-%s %s  %s\n", $5, $6, $7, $8, $NF}'
       echo "# 读某一份：harness-j-log sess <sid 或文件名>   跟随：tail -f $SESS_DIR/harness-<sid>.log"
       # 必须写 ${VAR} 紧跟全角括号：裸 $SESS_DIR_ALT（ 会把多字节字符吞进变量名，打出乱码。
       if [ -d "${SESS_DIR_ALT}" ] && [ "${SESS_DIR_ALT}" != "${SESS_DIR}" ] \
          && ls "${SESS_DIR_ALT}"/harness-*.log >/dev/null 2>&1; then
         echo "# 另有旧默认落点 ${SESS_DIR_ALT}（$(ls "${SESS_DIR_ALT}"/harness-*.log 2>/dev/null | wc -l | tr -dc '0-9') 份，多为未走脚本启动的残留）"
       fi
       ;;
  gc)  LATEST=$(ls -t "$GCLOG_DIR"/gc-*.log 2>/dev/null | head -1)
       if [ -n "$LATEST" ]; then echo "# $LATEST"; tail -"${2:-30}" "$LATEST"; else echo "无 GC 日志: $GCLOG_DIR"; fi ;;
  probe) LATEST=$(ls -t "$PROBE_DIR"/probe-*.log 2>/dev/null | head -1)
       if [ -z "$LATEST" ]; then
         echo "无探针日志: ${PROBE_DIR}probe-<pid>.log（探针未启用？看 bin/jvm-opts.sh 的 -javaagent 与 HARNESS_PROBE）"
       else
         echo "# $LATEST"; tail -"${2:-40}" "$LATEST"
       fi
       SNAP="$PROBE_DIR/probe.json"
       if [ -f "$SNAP" ]; then
         echo "# $SNAP (改于 $(file_mtime "$SNAP"))"
         if command -v python3 >/dev/null; then python3 -m json.tool "$SNAP" 2>/dev/null || cat "$SNAP"
         else cat "$SNAP"; fi
       fi ;;
  crash) FILES=$(ls -t "$GCLOG_DIR"/hs_err*.log "$GCLOG_DIR"/*.hprof 2>/dev/null)
       if [ -z "$FILES" ]; then echo "无崩溃现场: ${GCLOG_DIR}（hs_err*.log / *.hprof 都没生成＝JVM 没崩过）"; else
         echo "# 大小与时间（新→旧）"; ls -lht $FILES | awk '{print "  "$5"  "$6" "$7" "$8"  "$9}'
         NEWEST=$(echo "$FILES" | head -1)
         case "$NEWEST" in
           *.hprof) echo "# $NEWEST 是 heap dump，用 MAT/JVisualVM 打开；命令行速览：jhsdb jmap --histo --core ... 或 jmap -histo <pid>" ;;
           *) echo "# 最新 $NEWEST 尾部"; tail -40 "$NEWEST" ;;
         esac
       fi ;;
  jfr)  J=$(ls -t "$GCLOG_DIR"/*.jfr 2>/dev/null | head -1)
        BIN=$(jdk_bindir)
        # 空闲进程的录像还压在内存缓冲里（serve.jfr 可能是 0 字节）——进程活着就当场截一段再读。
        # pid 走 serve_pid 同源探测：pid 文件丢失（手工 nohup / kill -9）时也能截到。
        if [ -n "$J" ] && [ ! -s "$J" ] && [ -n "$SPID" ] && kill -0 "$SPID" 2>/dev/null && [ -x "${BIN:-/none}/jcmd" ]; then
          DUMP="$GCLOG_DIR/dump-$(date +%Y%m%d-%H%M%S).jfr"
          if "${BIN}/jcmd" "$SPID" JFR.dump name=harness-serve "filename=$DUMP" >/dev/null 2>&1 && [ -s "$DUMP" ]; then
            echo "# serve.jfr 尚未落 chunk，已从 pid $SPID 截取: $DUMP"
            J="$DUMP"
          fi
        fi
        if [ -z "$J" ]; then echo "无 JFR 录像: ${GCLOG_DIR}/*.jfr（serve 档位才有，见 bin/jvm-opts.sh）"
        elif [ ! -x "${BIN:-/none}/jfr" ]; then echo "未找到 jfr 工具（需要 JDK 21）；录像在 $J"
        else echo "# $J"; "${BIN}/jfr" summary "$J" 2>&1 | head -40; fi ;;
  db)  if ! command -v sqlite3 >/dev/null; then echo "未安装 sqlite3"; exit 1; fi
       if [ ! -f "$DB" ]; then
         echo "库不存在: $DB"
         echo "  工作区探测自 ${WS_FROM}；不对就显式指定：HARNESS_WORK_DIR=<目录> $0 db"
         ALT=$(ls -1 "$HOME"/.harness/harness.db "$HOME"/soft/ai/*/.harness/harness.db 2>/dev/null | head -3)
         [ -n "$ALT" ] && { echo "  本机其它候选:"; echo "$ALT" | sed 's/^/    /'; }
         exit 1
       fi
       echo "# $DB"
       sqlite3 "$DB" "select datetime(ts/1000,'unixepoch','localtime') t, type, substr(payload,1,90) from event order by seq desc limit ${2:-20};" ;;
  exit|exits)
       # 停服体检：把每次进程退出的"收尾是否完整"摊开。为什么需要这个视图而不是直接看 db：
       # process_exit 的 payload 里 source/pending/degraded 都在后段，db 那一条 substr(...,1,90)
       # 根本截不到，于是"优雅停"与"被 SIGKILL 代笔"在人眼里长得一模一样 —— 正是需求要消灭的歧义。
       # 三种行要能当场区分：
       #   jvm自述   = FlushSinks 写的（degraded 说明有步骤被预算跳掉/失败，但进程自己报告的）
       #   stop脚本代笔 = 它没响应 SIGTERM，被 kill -9；数据可能不完整，还得去查 -wal 残留
       #   坏json    = payload 不是合法 JSON（历史手写行），别当"没有记录"
       # json_extract 一律包 json_valid：SQLite 对畸形 JSON 是<b>报错</b>，一条坏行会让整表查询空手而归。
       if ! command -v sqlite3 >/dev/null; then echo "未安装 sqlite3"; exit 1; fi
       if [ ! -f "$DB" ]; then echo "库不存在: $DB（工作区探测自 ${WS_FROM}；不对就 HARNESS_WORK_DIR=<目录> $0 exit）"; exit 1; fi
       echo "# $DB  ← 历次停服（新→旧，最多 ${2:-10} 条）"
       echo "# 判读：第 2 列 = stop脚本代笔 ⇒ 该进程没响应 SIGTERM，在途 run/观测现场/-wal 可能已丢"
       echo "#       pending 非空 ⇒ 报告之后还有步骤没跑（wal-checkpoint 缺失就会留半截 -wal）"
       # SQL 走 heredoc 而不是双引号串：查询里既有 `$.source` 这种 JSONPath（双引号里得转义，
       # 漏一处就静默取不到值），又有人家注释里的中文引号（会提前把 shell 字符串闭合，实测报
       # "incomplete input"）。heredoc 两者都天然安全，也更短。
       sqlite3 "$DB" <<SQL 2>&1 | sed 's/^/  /'
select datetime(ts/1000,'unixepoch','localtime')
  || '  ' || case when not json_valid(payload) then '坏json'
                  when ifnull(json_extract(payload,'$.source'),'jvm')='stop-script'
                       then 'stop脚本代笔' else 'jvm自述' end
  || '  degraded=' || case when not json_valid(payload) then '?'
                  -- SQLite 把 JSON 布尔取成 1/0，这里还原成 true/false：与两个写入方的写法一致，
                  -- 也免得有人把 degraded=1 误读成"第 1 档降级"
                  else case json_extract(payload,'$.degraded')
                         when 1 then 'true' when 0 then 'false'
                         else ifnull('' || json_extract(payload,'$.degraded'),'<无字段>')
                  end                              -- 收内层 case（simple CASE）
                  end                              -- 收外层 case（坏json 那一档）
  || '  等待=' || case when not json_valid(payload) then '?'
                  else ifnull(json_extract(payload,'$.totalMs'),'-') || 'ms' end
  || '  pending=' || case when not json_valid(payload) then '?'
                  else ifnull((select group_concat(j.value,',') from json_each(e.payload,'$.pending') j),'-') end
  || '  steps=' || case when not json_valid(payload) then '?'
                  else ifnull((select group_concat(k.key||'='||json_extract(k.value,'$.status'),';')
                                from json_each(e.payload,'$.steps') k),'-') end
from event e
 where type='process_exit' order by seq desc limit ${2:-10};
SQL
       # 末尾判空必须写成 if：`[ ] && echo` 会让"有记录"这种正常情况返回非 0，
       # 而本 case 是脚本最后一条命令 → 整个 harness-j-log.sh exit 退出码变 1，
       # 调用方（CI / Agent 工具）会把一次成功的查看当成失败。
       N=$(sqlite3 "$DB" "select count(*) from event where type='process_exit';" 2>/dev/null)
       if [ "${N:-0}" = 0 ]; then
         echo "  无 process_exit 记录：要么这次停的库不对（见上面工作区），要么该 serve 从未正常停过"
         echo "  下一步：grep 'flush scope=process-exit' $LOG | tail -3"
       fi ;;
  ws)  echo "工作区 : $WS"; echo "数据目录: $WS/.harness"; echo "pid     : ${SPID:-无}"
       echo "结构化日志: $LOG"; echo "stderr 副本: $RAW_LOG"; echo "渲染流    : $RENDER_LOG"
       echo "会话日志  : $SESS_DIR"; echo "GC/JFR    : $GCLOG_DIR" ;;
  trace) echo "# $WS/.harness/traces"; ls -t "$WS/.harness/traces" 2>/dev/null | head -3 ;;
  *)  N="${1:-50}"
      case "$N" in ''|*[!0-9]*) N=50 ;; esac     # 非数字行数别把 tail 打崩
      if [ -f "$LOG" ]; then tail -"$N" "$LOG"; else _show "$LOG" "结构化日志" "$N"; fi ;;
esac
