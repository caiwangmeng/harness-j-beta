#!/bin/bash
# harness-j.sh —— Agent Harness 启动器（薄壳已于 2026-12-19 移除：命令名就是文件名）
#   harness-j.sh                启动/复用后台 Web 控制台并自动打开浏览器
#   harness-j.sh <子命令...>  透传给 CLI，如: harness-j.sh run -p "任务" / sessions / bench / serve 5000
#   harness-j.sh build       只打包不启动
# 自 2026-12-20 起，上面两种入口**每次启动都会先 `mvn clean package` 全量重打包**（约 30s），
# 因为 SystemPrompts/EngineDefaults 这类 static final 常量是编译期烧进字节码的，
# "改了源码+重启"不等于生效。不想等就显式写 HARNESS_AUTO_BUILD=0（详见 ensure_jar 上方注释）。
#
# 工作区（新建会话的默认目录 + .harness 数据目录落在哪）优先级：
#   HARNESS_WORK_DIR > HARNESS_WORKSPACE（兼容旧名） > 当前目录 $PWD
# 显式指定过 HARNESS_WORK_DIR 时，它赢过 $PWD——因为 serve 是常驻的，靠"在哪个目录敲命令"
# 决定工作区太脆弱：实测在家目录误启动一次，之后所有新会话都落在用户主目录。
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

set -u

# 脚本自身所在目录：既是兄弟脚本（harness-j-stop 等）的调用基准，也是下面推断工程根的锚点。
# 必须排在 HARNESS_J_HOME 之前——工程位置一律由「脚本在哪」推出来，绝不写死某台机器某个账号的路径，
# 否则换用户/换机器/改目录名就会静默失效（jar 找不到、前端 404、飞书配置读不到）。
BIN_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
# harness-j 工程根（含 pom.xml / bin / config）：默认＝脚本上一级。
# HARNESS_J_HOME 可显式覆盖，但覆盖值必须是绝对路径或相对当前目录可解析的路径。
HARNESS_J_HOME="${HARNESS_J_HOME:-$(cd "$BIN_DIR/.." && pwd -P)}"
# 仓库根（含 harness-front/、self/ 的那一层）：优先父目录里有 harness-front 的情况，
# 其次认为工程自身就是仓库根（有人把 harness-j 直接当 repo root 用）。
if [ -d "$HARNESS_J_HOME/../harness-front" ]; then
  HARNESS_REPO_ROOT="$(cd "$HARNESS_J_HOME/.." && pwd -P)"
else
  HARNESS_REPO_ROOT="$HARNESS_J_HOME"
fi
# 导出这两个：serve 是常驻 JVM，Java 侧 RepoPaths 靠它们定位仓库（jar 会被拷到
# ~/.harness/runtime 下跑，那时「代码在哪」推不出工程根，只有 env 这条链路可靠）。
# 注意：以前只赋值没 export，等于 Java 侧那条候选路径从未生效过。
export HARNESS_J_HOME HARNESS_REPO_ROOT
# 把本目录自注册进 PATH 并 export：serve 是常驻进程，它的 PATH 冻结在"谁把它启动"那一刻；
# Agent 派生的 bash 是非登录 shell 不读 rc 文件，PATH 里若只有失效的旧工程路径，
# 会话里 harness-j.sh / harness-j-stop.sh 就找不到（2026-12-18 目录迁移后实测踩到）。
case ":$PATH:" in *":$BIN_DIR:"*) ;; *) export PATH="$BIN_DIR:$PATH" ;; esac
JAR="$HARNESS_J_HOME/harness-cli/target/harness-cli-0.1.0-SNAPSHOT.jar"
# 从「每进程独立副本」启动，而不是直接跑 target 里的 jar：
# serve 常驻期间若有人 mvn package 覆盖同一个 jar，JVM 之后首次加载某个还没读过的类
# （典型是嵌套类 LlmException$AuthError）会拿到失效的 zip 中心目录偏移 → NoClassDefFoundError。
# 实测 11:15 就是这样打死了一个 run 线程，而且崩在错误处理路径上，真实报错被二次吞掉，
# 页面只表现为「突然没了」。副本让「重编译」与「正在跑的进程」彻底解耦。
RUN_DIR="${HARNESS_RUN_DIR:-$HOME/.harness/runtime}"
run_jar() {   # 打印本进程专属副本路径；任何环节失败都回退原 jar，绝不让启动挂掉
  local src="$1" dst
  mkdir -p "$RUN_DIR" 2>/dev/null || { echo "$src"; return; }
  # 兜底清理：kill -9 会漏删副本，这里删 1 天前的旧文件（正在跑的进程副本仍被句柄持有）
  find "$RUN_DIR" -name 'harness-cli-*.jar' -mtime +1 -delete 2>/dev/null
  dst="$RUN_DIR/harness-cli-$$.jar"
  cp -f "$src" "$dst" 2>/dev/null && echo "$dst" || echo "$src"
}

# ---- IM 通道外挂 jar（d-impl/harness-im-feishu）----
# 核心 fat jar 刻意不含 com.lark.*（21MB SDK），只有实现 jar 在时才追加到 classpath。
# 摘除方式（三选一，效果递减）：HARNESS_FEISHU=off ／ 不构建 -Pfeishu ／ 删 d-impl/harness-im-feishu。
harness_im_jar() {   # 存在则打印外挂 jar 路径，否则静默返回空（与 jvm-opts.sh 的探针挂载同理）
  local sw="${HARNESS_FEISHU:-}" jar
  case "$sw" in off|0|no|false) return 0 ;; esac
  jar="${HARNESS_FEISHU_JAR:-$HARNESS_J_HOME/d-impl/harness-im-feishu/target/harness-im-feishu-0.1.0-SNAPSHOT-all.jar}"
  [ -f "$jar" ] || return 0
  echo "$jar"
}

# 填充 HARNESS_LAUNCH（启动参数数组）。
# mode=serve 才考虑挂 IM：一次性命令（run/revert/deps…）用不到长连接，
# 多挂 21MB classpath 只会拖慢每次调用。
#
# ⚠ 挂了 IM 就会把启动形态从 `-jar X` 换成 `-cp X:IM dev.harnessj.cli.Main`，
#    serve_pid() 的 ps 匹配必须同时认这两种形态 —— 只改一处，harness-j-stop.sh 就找不到进程，
#    而 pid 文件在 kill -9 / 手工 nohup 后本来就不可信，那正是这条兜底存在的意义。
harness_launch() {
  local jar="$1" mode="$2" im copy
  copy="$(run_jar "$jar")"     # 副本机制照旧保留：重编译不打断正在跑的进程
  im=$([ "$mode" = serve ] && harness_im_jar)
  if [ -n "$im" ]; then
    HARNESS_LAUNCH=(-cp "$copy:$im" dev.harnessj.cli.Main)
    echo "[im] 通道实现 jar: $im" >&2
  else
    HARNESS_LAUNCH=(-jar "$copy")
  fi
}

CONF="$HARNESS_J_HOME/config/harness.conf"
# ---- 载入配置（JAVA_HOME / HARNESS_API_KEY / HARNESS_MODEL / HARNESS_WORK_DIR ...）----
# harness.conf 是纯 source，同名 Key 会直接把外部环境变量冲掉——而"命令行临时指定"必须赢过
# 常驻配置，否则 `HARNESS_PORT=5000 harness-j.sh` 会被 conf 悄悄改回 48080、日志写进别人正在看的
# 文件（实测踩过）。做法：先快照 → source → 回填非空原值。
# JAVA_HOME 是例外：conf 若显式写了它，就按 conf 走（本机系统默认 java 可能是 1.8，需要指定 21）；
# 但 conf 模板已不再写死绝对路径，改由 resolve-jdk.sh 探测——换机器不用改配置。
_E_WORK="${HARNESS_WORK_DIR:-}"; _E_WSP="${HARNESS_WORKSPACE:-}"
_E_PORT="${HARNESS_PORT:-}"; _E_PIDF="${HARNESS_PID_FILE:-}"
_E_LOGF="${HARNESS_LOG_FILE:-}"; _E_LOGD="${HARNESS_LOG_DIR:-}"; _E_WEB="${HARNESS_WEB_DIR:-}"
_E_LOGT="${HARNESS_LOG_TARGET:-}"; _E_REND="${HARNESS_RENDER_LOG:-}"
if [ -f "$CONF" ]; then
  # conf 里允许写 $HOME/$HARNESS_REPO_ROOT：source 时由 shell 展开（这两个变量上面已 export）。
  # HARNESS_REPO_ROOT 缺省（比如别人直接 source 本脚本外的路径）时兜一个推导值，
  # 否则 conf 里的 HARNESS_WORK_DIR=$HARNESS_REPO_ROOT 会展开成空串，工作区直接变成 "/"。
  : "${HARNESS_REPO_ROOT:=$(cd "$HARNESS_J_HOME/.." && pwd -P)}"; export HARNESS_REPO_ROOT
  set -a; . "$CONF"; set +a
fi
[ -n "$_E_WORK" ] && HARNESS_WORK_DIR="$_E_WORK"
[ -n "$_E_WSP" ] && HARNESS_WORKSPACE="$_E_WSP"
[ -n "$_E_PORT" ] && HARNESS_PORT="$_E_PORT"
[ -n "$_E_PIDF" ] && HARNESS_PID_FILE="$_E_PIDF"
[ -n "$_E_LOGF" ] && HARNESS_LOG_FILE="$_E_LOGF"
[ -n "$_E_LOGD" ] && HARNESS_LOG_DIR="$_E_LOGD"
[ -n "$_E_WEB" ] && HARNESS_WEB_DIR="$_E_WEB"
[ -n "$_E_LOGT" ] && HARNESS_LOG_TARGET="$_E_LOGT"
[ -n "$_E_REND" ] && HARNESS_RENDER_LOG="$_E_REND"
# conf 里的 HARNESS_WORK_DIR 只当 serve 的装配默认；一次性 CLI（run/bench/sessions…）仍以
# 当前目录为准，否则 run 的"每目录一个会话"（Assemble.deriveId）会被 conf 固定死。
_CONF_WORK="${HARNESS_WORK_DIR:-}"     # 此时只可能来自 conf（env 原值已在上面回填）
_WORK_FROM_ENV="${_E_WORK:-$_E_WSP}"
# 前端目录兜底：不再写死某台机器的绝对路径。实际取值见 resolve_web_dir()（在工作区定完之后算）。
PID_FILE="${HARNESS_PID_FILE:-$HOME/.harness-j.pid}"
# 三条流分三个落点，切勿合并（尤其别让下面两个与 HARNESS_LOG_TARGET 同名）：
#   LOG_FILE    ← 进程 stderr（log4j2 副本 + 未被门面接管的裸 stderr）。
#   RENDER_LOG  ← 进程 stdout（CLI 渲染流：token 碎片 + ANSI 色码）。
#   HARNESS_LOG_TARGET ← log4j2 自己写的滚动文件（无 ANSI、20MB×5），排查优先看它。
# 为什么不再复用 ~/.harness-j.log：那 36MB 是历史上 stdout+stderr 混写的产物，渲染碎片占了 99% 的行数，
#   把真正要看的结构化日志挤没 —— 这就是"全局日志像没维护"的直接原因。旧文件按原样留着不碰
#   （要做一次性回溯：grep -E '^20[0-9]{2}-' ~/.harness-j.log），新流各起一份干净的。
# 为什么不能同文件：log4j2 轮转是 rename，shell 重定向持的是旧 fd，会跟着被改名的 inode 写到 .1 里去，
#   表现为"轮转之后日志消失"。三类内容节奏不同，分开才守得住。
LOG_FILE="${HARNESS_LOG_FILE:-$HOME/.harness-j.stderr.log}"
RENDER_LOG="${HARNESS_RENDER_LOG:-$HOME/.harness-j.render.log}"
PORT="${HARNESS_PORT:-48080}"

# shell 重定向的两个文件不会自己轮转（只有 log4j2 那个会），长期跑实测涨到 36MB。
# 这里在每次启动时按大小顺一次手：渲染流一天就能写几十 MB，光靠启动点轮转对常驻不跑的
# 情形不够，但 serve 重启是本来就会发生的，够用且比在 shell 里起后台 watchdog 干净。
HARNESS_SHELL_LOG_KEEP="${HARNESS_SHELL_LOG_KEEP:-3}"     # 保留几份历史（0=不轮转）
HARNESS_SHELL_LOG_MAX="${HARNESS_SHELL_LOG_MAX:-20971520}" # 阈值 20MB，与 log4j2 的 SizeBased 对齐
rotate_shell_log() {   # $1=文件；只在超限且允许轮转时动
  local f="$1" sz i
  [ "${HARNESS_SHELL_LOG_KEEP:-3}" -gt 0 ] 2>/dev/null || return 0
  [ -f "$f" ] || return 0
  sz=$(wc -c <"$f" 2>/dev/null | tr -dc '0-9')
  [ "${sz:-0}" -gt "${HARNESS_SHELL_LOG_MAX:-20971520}" ] || return 0
  i="$HARNESS_SHELL_LOG_KEEP"
  while [ "$i" -gt 1 ]; do
    [ -f "$f.$((i - 1))" ] && mv -f "$f.$((i - 1))" "$f.$i"
    i=$((i - 1))
  done
  mv -f "$f" "$f.1"
  return 0
}

# ---- 工作区：HARNESS_WORK_DIR > HARNESS_WORKSPACE(旧名) > $PWD ----
WORK_DIR="${HARNESS_WORK_DIR:-${HARNESS_WORKSPACE:-$PWD}}"
# 来源标注：HARNESS_WORK_DIR 会被 serve 继承进 Agent 的 bash 环境，所以在会话里敲
# harness-j.sh status 看到的"期望"往往来自上层服务，而不是本地 cd —— 不写明来源就成了谜。
if [ -n "$_E_WORK" ]; then
  WORK_SRC="环境变量 HARNESS_WORK_DIR（本次显式指定，或继承自上层 serve）"
elif [ -n "$_E_WSP" ]; then
  WORK_SRC="环境变量 HARNESS_WORKSPACE（旧名）"
elif [ -n "$_CONF_WORK" ]; then
  WORK_SRC="config/harness.conf 常驻值"
else
  WORK_SRC='$PWD（本次敲命令的目录）'
fi
case "$WORK_DIR" in
  "~"|"~/"*) WORK_DIR="$HOME${WORK_DIR:1}" ;;
esac
# 相对路径也按「调用者所在目录」解析成绝对路径——serve 是常驻进程，之后没人知道它起步在哪。
case "$WORK_DIR" in /*) : ;; *) WORK_DIR="$PWD/$WORK_DIR" ;; esac
if ! WORK_DIR=$(cd "$WORK_DIR" 2>/dev/null && pwd -P); then
  echo "harness-j: 工作区不存在或不是目录：${HARNESS_WORK_DIR:-$PWD}" >&2
  echo "  改 HARNESS_WORK_DIR（config/harness.conf）或先创建该目录" >&2
  exit 2
fi
export HARNESS_WORK_DIR="$WORK_DIR"

# ---- 前端目录（webDir）：显式指定 > 仓库根推导 > 工作区兄弟 > 工程内 > 家目录约定 ----
# 原先这里写死 /Users/xxx/... 的绝对路径：换机器/换账号后 conf 一丢就直接指向空气，
# 页面表现为满屏 404 但看不出根因。改成按"工程在哪"推导，任何部署位置都能自洽。
resolve_web_dir() {
  # 布局名与 Java 侧 RepoPaths.REL_WEB_DIR 是同一约定；shell 引不到 Java 常量，
  # 两处同值需一起维护（改一边就会出现"脚本找到了、Java 找不到"这类分裂现象）。
  local rel="harness-front/harness-h5" cand
  for cand in "${HARNESS_WEB_DIR:-}" \
              "${HARNESS_REPO_ROOT:-$HARNESS_J_HOME/..}/$rel" \
              "$WORK_DIR/$rel" \
              "$WORK_DIR/../$rel" \
              "$HARNESS_J_HOME/$rel" \
              "$HOME/soft/ai/$rel"; do
    [ -n "$cand" ] || continue
    case "$cand" in "~"|"~/"*) cand="$HOME${cand:1}" ;; esac
    case "$cand" in /*) : ;; *) cand="$PWD/$cand" ;; esac
    if [ -d "$cand" ]; then (cd "$cand" && pwd -P); return 0; fi
  done
  # 全落空：仍返回第一个推导值，让 404 文案里能看到它找的是哪（调用方用 -d 再判缺失）
  printf '%s/%s' "${HARNESS_REPO_ROOT:-$HARNESS_J_HOME}" "$rel"
}
WEB_DIR="${WEB_DIR:-$(resolve_web_dir)}"
export HARNESS_WEB_DIR="$WEB_DIR"
# 只有起服务（无参=后台 serve / serve 子命令）才值得提醒：sessions/run 之类用不到前端，
# 为它们刷两行 WARN 只会让人觉得"这脚本坏了"。
maybe_warn_web() {
  case "${1:-serve}" in serve) ;; *) return 0 ;; esac
  [ -n "${WEB_DIR:-}" ] && [ -d "$WEB_DIR" ] && return 0   # 找得到就别刷提示
  echo "[web] 未找到前端目录，已回落 $WEB_DIR（后端与 API 正常，仅页面会 404）" >&2
  echo "[web]   放好 harness-front/harness-h5，或显式 HARNESS_WEB_DIR=<绝对路径> 后重启" >&2
}

# ---- 定位 JDK 21（JAVA_HOME 可能是系统默认的 1.8，见 bin/resolve-jdk.sh）----
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/resolve-jdk.sh"

# ---- 系统代理透传 ----
# macOS 的系统代理（scutil --proxy）只有走 SystemConfiguration 的程序才会用：JVM 会用，
# 但 bash 子进程里的 curl/git/mvn/npm 只认 http(s)_proxy 环境变量 → 直连被 RST，
# 表现为「同一台机器终端里能访问、Agent 里 curl 静默失败」。这里把系统代理导出给子进程。
if [ -z "${https_proxy:-}" ] && [ -z "${HTTPS_PROXY:-}" ] && command -v scutil >/dev/null 2>&1; then
  PXY=$(scutil --proxy | awk '
    /HTTPSEnable *: *1/ {he=1} /HTTPSProxy/ {hh=$3} /HTTPSPort/ {hp=$3}
    /SOCKSEnable *: *1/ {se=1} /SOCKSProxy/ {sh=$3} /SOCKSPort/ {sp=$3}
    END { if (he && hh && hp) print "http://" hh ":" hp;
          else if (se && sh && sp) print "socks5h://" sh ":" sp }')
  if [ -n "$PXY" ]; then
    export http_proxy="$PXY" https_proxy="$PXY" all_proxy="$PXY"
    export no_proxy="${no_proxy:-localhost,127.0.0.1,::1,.local,.internal}"
    echo "[proxy] 子进程继承系统代理: $PXY"
  fi
fi
# 注：上面那组 *_proxy/no_proxy 环境变量只给 bash 子进程（curl/git/mvn）用，JVM 不认。
# JVM 侧走 macOS 系统代理，例外项由 -Dhttp.nonProxyHosts 给（见 bin/jvm-opts.sh）。

# ---- JVM 参数（本机 2核4线程/8GB 定档；逐项说明见 bin/jvm-opts.sh）----
. "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/jvm-opts.sh"

# ---- Maven 打包：每次启动都「全量」重建（旧逻辑是 jar 缺失才建，已于 2026-12-20 废弃）----
# 为什么必须每次重编译，而不是"jar 存在就用"：
#   SystemPrompts.KERNEL 是 static final String，属于**编译期常量**，会被烧进字节码；
#   harness-context 里 `private static final String KERNEL = SystemPrompts.KERNEL;` 还会二次内联。
#   于是"改了 .java + 重启进程"完全不等于生效——2026-12-20 实测：13:35 提交新提示词，
#   15:54 重启 serve，加载的仍是 12-19 14:36 的 class，页面看到的还是 4 条老规则。
# 为什么必须带 clean（不做增量）：
#   跨模块常量内联意味着改动会扩散到所有引用方的字节码；增量编译在 -pl 单模块或
#   依赖图判定不严时会漏掉下游模块，表现为"只有一半模块是新的"。全量重编实测 29s（依赖已缓存），
#   比"少等 29 秒但怀疑跑的是旧代码"划算得多。
# 逃生开关：HARNESS_AUTO_BUILD=0 → 跳过重打包直接用现有 jar（离线/赶时间时用）。
build_hint() {
  echo "缺少可执行 jar，先构建：cd $HARNESS_J_HOME && ${JAVA_HOME:+JAVA_HOME=\"$JAVA_HOME\" }mvn -q clean package -DskipTests"
}
# mvn 只看 JAVA_HOME，而本机系统默认常是 1.8（javac 会报「不是语句/孤立的 case」这类看不懂的语法错）
# → 回退到 JAVA_BIN 所在的 JDK（resolve-jdk 已确认它是 ${NEED_JDK}+；不是有效 JDK 就放弃）
mvn_jdk() {
  jdk_ok "${JAVA_HOME:-}/bin/java" && return 0
  [ -n "${JAVA_BIN:-}" ] || return 1
  H=$(cd "$(dirname "$(dirname "$JAVA_BIN")")" 2>/dev/null && pwd) || return 1
  jdk_ok "$H/bin/java" || return 1
  export JAVA_HOME="$H"
}
# 需要跨 clean 保住的 jar：除 cli fat jar 外，还有两个「不在 reactor 默认构建内」的外挂件
# —— feishu 由 -Pfeishu 才编，探针 serve 启动即挂。它们若在 clean 后没能重建，
# 会让 IM 通道静默消失 / 探针挂空，比主 jar 旧一点更难查。
BUILD_KEEP="harness-cli/target/harness-cli-0.1.0-SNAPSHOT.jar
d-impl/harness-im-feishu/target/harness-im-feishu-0.1.0-SNAPSHOT-all.jar
d-impl/harness-probe-agent/target/harness-probe-agent-0.1.0-SNAPSHOT.jar"

# clean 前先把上一次的产物挪到 target 之外：失败时还能原样放回，让「回退旧 jar」真的有事可做
backup_jars() {
  local bak="$HARNESS_TMP_DIR/build-keep" rel src
  mkdir -p "$bak" 2>/dev/null || return 1
  for rel in $BUILD_KEEP; do
    src="$HARNESS_J_HOME/$rel"
    [ -f "$src" ] || continue
    # 飞书 all.jar 不在默认 reactor 内，clean 根本不会碰它（实测 inode 不变）——
    # 内容没变就别每次白拷 28MB，本机盘慢，这一步能省 1~2s。
    [ -f "$bak/$(basename "$rel")" ] && cmp -s "$src" "$bak/$(basename "$rel")" && continue
    cp -f "$src" "$bak/$(basename "$rel")" 2>/dev/null
  done
  echo "$bak"
}
restore_jars() {   # $1=备份目录；只补 target 里缺失的那些，绝不覆盖已重建出来的新货
  local bak="$1" rel name dst
  [ -d "$bak" ] || return 0
  for rel in $BUILD_KEEP; do
    name="$(basename "$rel")"; dst="$HARNESS_J_HOME/$rel"
    [ -f "$dst" ] && continue
    [ -f "$bak/$name" ] || continue
    mkdir -p "$(dirname "$dst")" 2>/dev/null || continue
    cp -f "$bak/$name" "$dst" 2>/dev/null && echo "[build] 已回位旧产物: $dst" >&2
  done
}
build_jar() {
  if ! command -v mvn >/dev/null 2>&1; then
    echo "[build] 未找到 mvn，无法重打包：安装 Maven，或用 HARNESS_AUTO_BUILD=0 明确沿用现有 jar" >&2
    return 1
  fi
  if ! mvn_jdk; then
    echo "[build] 重打包需要 JDK ${NEED_JDK} 的 JAVA_HOME（当前 JAVA_HOME=${JAVA_HOME:-未设置}）" >&2
    return 1
  fi
  # mvn 自身也是 JDK 21 进程，默认 Xmx=物理内存1/4=2G；本机空闲只剩百来 MB，这里封顶
  export MAVEN_OPTS="${MAVEN_OPTS:--Xmx512m -XX:MaxMetaspaceSize=192m -Djava.io.tmpdir=$HARNESS_TMP_DIR}"
  mkdir -p "$HARNESS_TMP_DIR" 2>/dev/null   # build.log / build-keep 都要落在这里
  local bak; bak="$(backup_jars)"   # 必须在 clean 之前
  echo "[build] 全量重打包：cd $HARNESS_J_HOME && mvn -q clean package -DskipTests（JAVA_HOME=${JAVA_HOME}，约 30s）"
  # 管道会把退出码换成最后一个命令(tail)的，mvn 失败就查不出来了 → 显式 pipefail；
  # 本脚本只 set -u，这里用子 shell 承接，不改全局选项影响后面的逻辑。
  local rc=0
  ( set -o pipefail
    cd "$HARNESS_J_HOME" && mvn -q clean package -DskipTests 2>&1 \
      | tee "$HARNESS_TMP_DIR/build.log" | tail -20
  ) || rc=$?
  # 成败一律以 mvn 退出码为准，不能用「jar 在不在」判断：mvn 是逐模块跑 clean→package 的，
  # 失败点若在靠前的模块（如 harness-common），后面的 harness-cli/target 根本没轮到被 clean，
  # 旧 jar 会完好地【幸存】下来——只看文件存在就会误判成功，静默跑旧构建（实测踩过）。
  if [ "$rc" -ne 0 ]; then
    echo "[build] 打包失败(exit=$rc)，完整日志: $HARNESS_TMP_DIR/build.log" >&2
    [ -n "$bak" ] && restore_jars "$bak"
    return 1
  fi
  if [ ! -f "$JAR" ]; then
    echo "[build] mvn 报告成功但没产出 $JAR" >&2
    [ -n "$bak" ] && restore_jars "$bak"
    return 1
  fi
  [ -n "$bak" ] && restore_jars "$bak"   # 外挂件这次没编出来的话也补回去
  return 0
}
jar_stamp() {   # jar 的构建时间，用于告警里说清"旧"到什么程度
  # BSD(stat -f) 与 GNU(stat -c) 语法不兼容，硬写一种在另一平台上只会输出"未知"（静默失效），
  # 于是"跑的到底是哪天构建的 jar"这条关键排障线索就没了 → 两种都试。
  local f="$1" t
  t=$(stat -f '%Sm' -t '%Y-%m-%d %H:%M' "$f" 2>/dev/null) && [ -n "$t" ] && { echo "$t"; return; }
  t=$(stat -c '%y' "$f" 2>/dev/null | cut -c1-16) && [ -n "$t" ] && { echo "$t"; return; }
  echo "未知"
}

# 打开浏览器：macOS 用 open，Linux 用 xdg-open，都没有就只打印地址（绝不能因为弹不出
# 浏览器就让启动流程报错——serve 已经起来了，这是最不该打断用户的一步）。
open_url() {
  local u="$1"
  if command -v open >/dev/null 2>&1; then open "$u" 2>/dev/null && return 0
  elif command -v xdg-open >/dev/null 2>&1; then xdg-open "$u" >/dev/null 2>&1 && return 0
  fi
  echo "  （未找到浏览器打开命令，请手动访问）$u"
  return 0
}

ensure_jar() {
  if [ "${HARNESS_AUTO_BUILD:-1}" = "0" ]; then
    [ -f "$JAR" ] || { build_hint; return 1; }
    echo "[build] HARNESS_AUTO_BUILD=0 → 跳过重打包，沿用现有 jar（构建于 $(jar_stamp "$JAR")）"
    echo "[build] 注意：源码若有改动将不会生效（SystemPrompts 这类编译期常量尤其如此）"
    return 0
  fi
  build_jar && return 0
  # 重打包失败 → 按约定"回退旧 jar + 醒目告警"，绝不让启动挂死
  if [ -f "$JAR" ]; then
    echo "" >&2
    echo "================================================================" >&2
    echo "!!! [build] 重打包失败，本次将使用【旧 jar】启动" >&2
    echo "!!!         旧 jar 构建于 $(jar_stamp "$JAR")" >&2
    echo "!!!         ⇒ 你之后的源码改动（尤其是 SystemPrompts / EngineDefaults" >&2
    echo "!!!           这类 static final 编译期常量）在本次运行里【不会生效】，" >&2
    echo "!!!           行为对不上代码时先回来查这里，别去改提示词或配置。" >&2
    echo "!!!         完整日志: $HARNESS_TMP_DIR/build.log" >&2
    echo "================================================================" >&2
    echo "" >&2
    return 0
  fi
  echo "[build] 重打包失败且无可用旧 jar，放弃启动" >&2
  return 1
}

# ---- serve 进程探测 ----
# pid 文件不可作为唯一依据：手工 nohup / kill -9 / stop 中途失败都会让它与真实进程脱钩，
# 于是"已在运行"判断失效 → 脚本走到端口检查报错，而用户以为重启成功了，实际还在用旧工作区。
# 三级兜底：pid 文件 → 端口监听者 → 全量 ps 匹配 `-jar …harness-cli….jar serve`。

# 谁在监听 $PORT：首选 lsof（mac/Linux 都有）；没装 lsof 的极简 Linux 镜像回落 ss/netstat。
port_listeners() {
  if command -v lsof >/dev/null 2>&1; then
    lsof -nP -iTCP:"$PORT" -sTCP:LISTEN -t 2>/dev/null
    return 0
  fi
  if command -v ss >/dev/null 2>&1; then
    ss -ltnp 2>/dev/null | tr -d ' ' | grep -oE 'pid=[0-9]+' | cut -d= -f2 | sort -u
    return 0
  fi
  netstat -ltnp 2>/dev/null | awk -v p=":$PORT\$" '$4 ~ p {split($7,a,"/"); print a[1]}' | sort -u
}

listens_port() {   # 该 pid 是否真的在监听 $PORT（多端口实例/并行测试必须靠它区分）
  case " $(port_listeners | tr '\n' ' ') " in *" $1 "*) return 0 ;; *) return 1 ;; esac
}

serve_pid() {
  local p
  if [ -f "$PID_FILE" ]; then
    p=$(tr -dc '0-9' <"$PID_FILE" 2>/dev/null)
    if [ -n "$p" ] && kill -0 "$p" 2>/dev/null && listens_port "$p"; then echo "$p"; return 0; fi
  fi
  p=$(port_listeners | head -1)
  [ -n "$p" ] && { echo "$p"; return 0; }
  # 兜底：pid 文件丢了/过时时（手工 nohup、kill -9、stop 中途失败）按命令行找，
  # 但必须校验监听端口——否则 HARNESS_PORT=5000 起测试实例会被 48080 上的正式服务误拦。
  # 匹配两种启动形态（harness_launch 据 IM jar 是否存在二选一）：
  #   -jar X.jar serve                     （无飞书实现）
  #   -cp X.jar:IM.jar dev.harnessj.cli.Main serve   （挂了飞书通道）
  # 后面的 ( [^ ]+)* 负责吃掉 -cp 形态多出的主类名 token。
  for p in $(ps -ww -eo pid=,command= 2>/dev/null \
             | grep -E -- '(-jar|-cp) [^ ]*harness-cli[^ ]*\.jar( [^ ]+)* serve' | awk '{print $1}'); do
    kill -0 "$p" 2>/dev/null || continue
    listens_port "$p" || continue
    echo "$p"; return 0
  done
  return 1
}

# 进程真实 cwd —— 决定 .harness 数据目录与（未显式传 --dir 时的）会话默认目录。
# 进程真实 cwd。lsof 优先（跨 mac/Linux 一致）；没装 lsof 时 Linux 可走 /proc，mac 无解就返回空。
proc_cwd() {
  local c=""
  command -v lsof >/dev/null 2>&1 && c=$(lsof -a -p "$1" -d cwd -Fn 2>/dev/null | sed -n 's/^n//p' | head -1)
  [ -z "$c" ] && [ -r "/proc/$1/cwd" ] && c=$(readlink "/proc/$1/cwd" 2>/dev/null)
  printf '%s' "$c"
}

port_busy_by_other() {   # 端口被占用，但占用者不是我们认得的 serve
  local p="$1" q
  q=$(port_listeners | head -1)
  [ -n "$q" ] && [ "$q" != "$p" ]
}

# ---- build / status ----
if [ "${1:-}" = "build" ]; then
  build_jar || exit 1
  echo "[build] OK → $JAR"
  exit 0
fi
if [ "${1:-}" = "status" ]; then
  CUR=$(serve_pid || true)
  echo "harness-j.sh status"
  echo "  期望工作区 : $WORK_DIR   ← $WORK_SRC"
  # 工程自定位结果：换机器/换账号后页面 404、jar 找不到时，先看这三行对不对
  echo "  工程根     : $HARNESS_J_HOME"
  echo "  仓库根     : $HARNESS_REPO_ROOT"
  if [ -d "$WEB_DIR" ]; then
    echo "  前端目录   : $WEB_DIR"
  else
    echo "  前端目录   : $WEB_DIR （不存在！serve 起来后页面会 404，用 HARNESS_WEB_DIR 指定）"
  fi
  echo "  端口       : $PORT"
  if [ -f "$PID_FILE" ]; then
    echo "  pid 文件   : $PID_FILE (存在，内容 $(tr -dc '0-9' <"$PID_FILE"))"
  else
    echo "  pid 文件   : $PID_FILE (缺失——serve 若还活着，说明上次非正常退出)"
  fi
  if [ -z "$CUR" ]; then
    echo "  serve      : 未运行"
  else
    CWD_NOW=$(proc_cwd "$CUR")
    echo "  serve      : pid $CUR 存活"
    echo "  实际 cwd   : ${CWD_NOW:-未取到}   $( [ "$CWD_NOW" = "$WORK_DIR" ] && echo '(与工作区一致)' || echo '(与工作区不一致!)')"
    echo "  停止       : harness-j-stop.sh"
  fi
  echo "  日志       : ${HARNESS_LOG_TARGET:-$HOME/.harness-j/harness.log}  ← 结构化(带时间戳·可 grep)"
  echo "               $LOG_FILE  ← stderr 副本"
  echo "               $RENDER_LOG  ← stdout 渲染流(带 ANSI)"
  echo "               读法: harness-j-log.sh [n|follow|sessions]"
  exit 0
fi

# ---- 带参数：透传 CLI（前台） ----
if [ "$#" -gt 0 ]; then
  ensure_jar || exit 1
  # serve 子命令用常驻档，其余一次性命令用省启动档
  if [ "$1" = serve ]; then
    maybe_warn_web serve
    harness_jvm_opts serve
    # 没显式给目录就补上，让 serve 的装配工作区 = 本次认知的工作区，
    # 而不是取决于"这条命令是在哪个 pwd 敲的"。（一次性命令不注入：它们各有自己的 -d 语义）
    case "$*" in
      *" -d "*|*" -d"/*|*" --dir "*|*" --workdir "*) : ;;
      *) set -- "$@" --dir "$WORK_DIR" ;;
    esac
  else
    harness_jvm_opts cli
  fi
  # 非 serve 的一次性命令：conf 来源的工作区不注入环境，让它按 pwd 走（调用方显式给的除外）
  if [ "$1" != serve ] && [ -z "$_WORK_FROM_ENV" ]; then
    unset HARNESS_WORK_DIR HARNESS_WORKSPACE
  fi
  harness_launch "$JAR" "${1:-}"
  exec "$JAVA_BIN" "${HARNESS_JVM_OPTS[@]}" "${HARNESS_LAUNCH[@]}" "$@"
fi

# ---- 无参数：启动/复用后台 Web 控制台 ----
CUR=$(serve_pid || true)
if [ -n "$CUR" ]; then
  CWD_NOW=$(proc_cwd "$CUR")
  if [ "$CWD_NOW" = "$WORK_DIR" ]; then
    echo "harness-j 已在运行 (pid $CUR) → http://localhost:$PORT  工作区=$CWD_NOW"
    open_url "http://localhost:$PORT"
    exit 0
  fi
  # 服务活着但工作区不对：绝不能"顺手复用"，否则新会话又落到别的目录
  echo "harness-j serve 已在运行，但工作区与本次期望不一致："
  echo "    正在运行 pid $CUR  工作区=${CWD_NOW:-未取到}"
  echo "    本次期望 ($WORK_SRC)  $WORK_DIR"
  if [ "${HARNESS_RESTART:-0}" = "1" ]; then
    echo "  HARNESS_RESTART=1 → 自动重启到新工作区"
    "$BIN_DIR/harness-j-stop.sh" || true
  else
    echo "  换工作区请重启服务（会中断正在跑的会话）："
    echo "      harness-j-stop.sh && cd $WORK_DIR && harness-j.sh"
    echo "    或一条命令：HARNESS_RESTART=1 harness-j.sh"
    echo "  只想沿用现有服务就忽略本提示；逐会话切目录可在页面顶部改（POST /api/workdir）"
    exit 3
  fi
fi
maybe_warn_web serve
ensure_jar || exit 1
if port_busy_by_other "${CUR:-}"; then
  echo "端口 $PORT 已被非 harness 进程占用，可先执行 harness-j-stop.sh 或用 HARNESS_PORT=5000 harness-j.sh"; exit 1
fi

# 后台启动 serve：cd 到工作区（决定 dataDir），同时显式 --dir 传给装配，两者不再依赖调用者 pwd
harness_jvm_opts serve
# 轮转必须在 nohup 之前：子进程长期持有 fd，mv 之后再 rotate 会让它继续写被改名的旧 inode。
rotate_shell_log "$LOG_FILE"
rotate_shell_log "$RENDER_LOG"
echo "[jvm] ${HARNESS_JVM_OPTS[*]}" >>"$LOG_FILE"
harness_launch "$JAR" serve
echo "[launch] ${HARNESS_LAUNCH[*]}" >>"$LOG_FILE"
# stdout(渲染流) 与 stderr(log4j2) 分文件落：混写时 ANSI 碎片会把结构化日志挤没（详见上面 LOG_FILE 注释）。
( cd "$WORK_DIR" && exec nohup "$JAVA_BIN" "${HARNESS_JVM_OPTS[@]}" \
    "${HARNESS_LAUNCH[@]}" serve "$PORT" --dir "$WORK_DIR" \
    >>"$RENDER_LOG" 2>>"$LOG_FILE" ) &
echo $! > "$PID_FILE"

# 等待就绪（最多 25s）
for _ in $(seq 1 50); do
  curl -s -m 1 "http://localhost:$PORT/" >/dev/null 2>&1 && break
  sleep 0.5
done
if ! curl -s -m 1 "http://localhost:$PORT/" >/dev/null 2>&1; then
  echo "启动失败，查看日志：tail -50 ${HARNESS_LOG_TARGET:-$HOME/.harness-j/harness.log}（结构化）/ $LOG_FILE（stderr）/ $RENDER_LOG（渲染流）"; exit 1
fi

echo "harness-j 已启动  pid=$(cat "$PID_FILE")  工作区=$WORK_DIR"
echo "  →  http://localhost:$PORT   (日志: ${HARNESS_LOG_TARGET:-$HOME/.harness-j/harness.log}，停止: harness-j-stop.sh)"
open_url "http://localhost:$PORT"
