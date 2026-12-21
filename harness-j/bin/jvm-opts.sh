# harness-j —— JVM 参数装配（被 bin/harness-j.sh 与 config/harness.sh source；bash 3.2 兼容）
# 本机基线：macOS 12.7 x86_64 / i5-5257U 2核4线程 / 8GB（实测空闲 174MB、swap 剩 474MB）
#           Temurin 21.0.13.1；空载 serve 进程 RSS 54MB、committed 堆 26MB、YGC 80 次 0.36s、FGC 0。
# 无参启动时 JVM ergonomics 默认给 MaxHeapSize=物理内存1/4=2G，对本机偏大 → 下面显式封顶并让堆可归还。
#
# 覆盖方式（写进 config/harness.conf 即可，脚本 set -a source 它）：
#   HARNESS_JAVA_OPTS="..."       整套替换当前模式的默认参数（自计时用；务必放在 -jar 之前，否则会被当成
#   HARNESS_JAVA_OPTS_EXTRA="..." 在默认参数后追加（推荐：加 -Djdk.tracePinnedThreads=full 之类排障项）
#   HARNESS_PROBE=off|serve|on    进程自述探针（-javaagent）：off 全关 / serve 只挂常驻（默认）/ on 含一次性命令
#   HARNESS_PROBE_INTERVAL=60     心跳秒数（0=只出启动横幅与告警判定之外的周期读数）
#   HARNESS_PROBE_JAR=<路径>      探针 jar 位置（默认 d-impl/harness-probe-agent/target/…）
# 排障项默认不开：tracePinnedThreads 有可观开销，NativeMemoryTracking 有 5% 左右 native 开销。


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

HARNESS_TMP_DIR="${HARNESS_TMP_DIR:-$HOME/.harness/tmp}"     # sqlite-jdbc 解 libsqlitejdbc.dylib 的地方
# HOME 缺失（cron / 某些 CI runner 会这样）时上面的展开会变成 "/.harness/tmp"，
# 于是 mkdir 直接失败、sqlite 解包回落系统 /tmp —— 现象是"偶发打不开 db"。兜一个可写目录。
case "$HARNESS_TMP_DIR" in
  /.harness/*|/.harness) HARNESS_TMP_DIR="${TMPDIR:-/tmp}/harness-tmp" ;;
esac
HARNESS_LOG_DIR="${HARNESS_LOG_DIR:-$HOME/.harness/logs}"    # GC 日志 / heap dump / hs_err
case "$HARNESS_LOG_DIR" in
  /.harness/*|/.harness) HARNESS_LOG_DIR="${TMPDIR:-/tmp}/harness-logs" ;;
esac
# 日志主目录：log4j2 的结构化滚动日志与 serve 的 stdout/stderr 镜像都归这里（与 .harness-j.log 同族）。
HARNESS_LOG_HOME="${HARNESS_LOG_HOME:-$HOME/.harness-j}"
# log4j2 RollingFile 的落点。注意变量名：门面读的是 HARNESS_LOG_TARGET（或 -Dharness.log.file），
# 而 shell 重定向用的是 HARNESS_LOG_FILE —— 两者不同名是历史上"以为开了文件日志其实没开"的根因，
# 见 d-impl/harness-log-log4j2/.../Log4j2Provider.java 的 file()。设了它才会装载 console-file.xml。
HARNESS_LOG_TARGET="${HARNESS_LOG_TARGET:-$HARNESS_LOG_HOME/harness.log}"
mkdir -p "$HARNESS_TMP_DIR" "$HARNESS_LOG_DIR" "$HARNESS_LOG_HOME" 2>/dev/null
# RunLog 的会话日志现在落在 $HARNESS_TMP_DIR/harness/logs，系统不再回收 → 本地按天数收（0=关）
HARNESS_TMP_KEEP_DAYS="${HARNESS_TMP_KEEP_DAYS:-14}"
# 兼容期再扫一遍旧默认落点 $TMPDIR/harness/logs：不走 bin/harness-j.sh 的启动（IDE、裸 java -jar、
# e2e 脚本在 /private/tmp/xxx 里直起进程）不会注入 -Djava.io.tmpdir，RunLog 就会写到那儿，
# 而那份既不在活跃目录、也不在任何回收路径下 —— 实测攒下过 42 个无人管的孤儿文件。
# 注意：这是对 $TMPDIR 的删除动作，只按 HARNESS_TMP_KEEP_DAYS 阈值走；不想让它碰临时目录就设 0。
_RJ="${TMPDIR:-/tmp}"; _RJ="${_RJ%/}/harness/logs"   # TMPDIR 末自带 '/'，不去掉会拼成 /tmpharness/logs
for _rl in "$HARNESS_TMP_DIR/harness/logs" "$_RJ"; do
  [ "$HARNESS_TMP_KEEP_DAYS" -gt 0 ] 2>/dev/null || break
  [ -d "$_rl" ] || continue
  find "$_rl" -name 'harness-*.log' -type f -mtime +"$HARNESS_TMP_KEEP_DAYS" -delete 2>/dev/null
done
unset _rl _RJ

# ---- 两类模式共用的系统属性 ----
# java.io.tmpdir / org.sqlite.tmpdir：/tmp 里 3 天未访问的文件会被 macOS 清理，而常驻 serve 常常跑上旬，
#   重连 SQLite 或新建会话时会取不到已删的 native 库。钉到自己目录。
#   副作用：RunLog 把会话运行日志写到 <java.io.tmpdir>/harness/logs（见 cli/RunLog.java:46），
#   挪出 /tmp 后系统不会再清 → 下面自己按保留天数收，避免无声涨盘。
# stdout/stderr.encoding：本机 native.encoding 已是 UTF-8，但 nohup 落盘 / LANG=C 场景会变 ANSI，中文转 '?'。
# user.timezone：与 harness-j-log db 里 sqlite datetime(...,'localtime') 的口径对齐。
# http.nonProxyHosts / socksNonProxyHosts：macOS 的 JDK 启动即读系统代理（实测 https.proxyHost=127.0.0.1:7897，
#   ProxySelector 对 *.aliyuncs.com 返回该代理）。让国内模型网关直连：少一跳、避免代理软件退出后
#   常驻进程仍拿着旧代理把 LLM 调用全打死；localhost 是防止自调用 /api 被代理。
#   ★ 两个属性都必须给：它们各管各的协议族，http.nonProxyHosts 对 SOCKS 连接无效。
#     本机 scutil 同时开了 HTTPSProxy 与 SOCKSProxy（都是 127.0.0.1:7897），JDK 因此还会设
#     socksProxyHost=127.0.0.1 这个<b>全局</b>属性，任何 raw Socket 连接都会被塞进 SOCKS——
#     飞书 SDK 的 wss 正是走这条路。实测（JDK 21，连 msg-frontier.feishu.cn:443）：
#       只给 http.nonProxyHosts   → LOCAL=127.0.0.1（走了 SOCKS）
#       补上 socksNonProxyHosts   → LOCAL=192.168.18.154（本机网卡，真直连）
#     旧注释里写"已把 *.feishu.cn 收进白名单"是错的，长连接其实一直挂在代理上。
# jdk.httpclient.keepalive.timeout：默认 1200s，网关空闲断链后池里留陈旧连接，表现为「首次调用 reset、
#   重试才成功」，而 RetryPolicy(最多 10 次) 会把它掩盖成偶发慢。
# 代理例外表（http 与 socks 共用一份，见下方两个 -D）。config/harness.conf 可覆盖，
# 追加自己的内网域名时要把原有项带上，别整体顶掉 *.feishu.cn / *.aliyuncs.com。
HARNESS_NON_PROXY_HOSTS="${HARNESS_NON_PROXY_HOSTS:-localhost|127.*|[::1]|*.aliyuncs.com|*.feishu.cn}"
# 时区：默认沿用工程既有约定（日志时间戳与 harness-j-log 里 sqlite datetime(...,'localtime') 对齐）。
# 跨机器可覆盖：HARNESS_TIMEZONE=UTC 换成自己的时区；HARNESS_TIMEZONE= （显式置空）则跟随系统时区。
# 注意用 ${VAR-def} 而非 ${VAR:-def}——后者会把"显式置空 = 跟随系统"也吃掉。
HARNESS_TIMEZONE="${HARNESS_TIMEZONE-Asia/Shanghai}"
HARNESS_OPTS_NET=(
  "-Djava.io.tmpdir=$HARNESS_TMP_DIR"
  "-Dorg.sqlite.tmpdir=$HARNESS_TMP_DIR"
  "-Dharness.log.file=$HARNESS_LOG_TARGET"
  # 时区：默认沿用本机约定（Asia/Shanghai，与 harness-j-log 里 sqlite datetime(...,'localtime')
  # 以及日志时间戳口径对齐）。换到别的时区的机器想跟着系统走，就在 conf 里设 HARNESS_TIMEZONE=""。
  ${HARNESS_TIMEZONE:+-Duser.timezone=$HARNESS_TIMEZONE}
  -Dstdout.encoding=UTF-8
  -Dstderr.encoding=UTF-8
  # *.feishu.cn：飞书开放平台（IM 通道长连接）。实测三个域名 open.feishu.cn / msg-frontier.feishu.cn /
  #   internal-api-lark-account.feishu.cn 直连全通，而 macOS 的 JDK 默认会把它们也塞给系统代理
  #   （实测 ProxySelector 对 open.feishu.cn 返回 127.0.0.1:7897）。常驻 serve 挂着长连接，
  #   一旦代理软件退出/重启，连接就永久断掉，且表现为"飞书没反应"而非报错——与上面
  #   *.aliyuncs.com 是同一条理由，故一并收进白名单。
  # ★ http 与 socks 两个例外表共用同一份字符串：飞书 wss 走的是 raw Socket，只被
  #   socksNonProxyHosts 管（见上方实测）。漏了它，本条白名单形同虚设。
  "-Dhttp.nonProxyHosts=$HARNESS_NON_PROXY_HOSTS"
  "-DsocksNonProxyHosts=$HARNESS_NON_PROXY_HOSTS"
  -Djdk.httpclient.keepalive.timeout=30
)

# ---- 常驻 Web 控制台（serve）：稳态长跑，要可观测 + 能把内存还给系统 ----
HARNESS_OPTS_SERVE=(
  -server
  -Xms96m                       # 空载 committed 才 26MB，默认 InitialHeapSize=128m 在缺内存的机器上是白占
  -Xmx768m                      # 1M token 正文≈4~8MB，一轮请求体+Jackson 中间态+视图副本+摘要输入按 20 份并发估 ≈300MB，留一倍余量
  -XX:MaxMetaspaceSize=192m     # 实测用 33MB 且无框架/无动态类生成；给上限是为了 native 增长可被察觉，而非真要用满
  -XX:ReservedCodeCacheSize=128m  # 默认 240m，本项目 JIT 需求远小于此
  -XX:MaxDirectMemorySize=128m  # 默认 0=等同 Xmx；NIO/HttpServer 的堆外要有界
  -XX:+UseG1GC                  # 保持默认。2 核机器别上 ZGC/Shenandoah：并发线程抢的就是那 4 个硬线程
  -XX:MaxGCPauseMillis=200      # REPL 流式与 SSE 是吞吐型场景，200ms 免得 G1 为压停顿狂做 young GC
  -XX:G1HeapRegionSize=4m       # 默认 region 1m ⇒ ≥1MB 的大字符串（整段 tool 输出/超长请求体）全成 humongous，直进老年代难回收
  -XX:SoftMaxHeapSize=384m      # 软上限：突发仍可用到 Xmx，但空闲时愿意缩回去
  -XX:G1PeriodicGCInterval=300000 -XX:+G1PeriodicGCInvokesConcurrent  # 大会话结束后每 5 分钟做一次并发周期 GC 并 uncommit，把 RAM 还给系统
  -XX:+HeapDumpOnOutOfMemoryError "-XX:HeapDumpPath=$HARNESS_LOG_DIR"
  -XX:+ExitOnOutOfMemoryError   # 半死不活的 serve 会占着端口，让 bin/harness-j.sh 误判「已在运行」并打开打不开的页面
  "-XX:ErrorFile=$HARNESS_LOG_DIR/hs_err_pid%p.log"  # 默认写 cwd（＝Agent 工作区＝git 仓库），崩溃日志会污染 git status
  # GC 日志：轮转 5×20MB。刻意不带 safepoint（本机 2s 就一条 Cleanup，一天十几 MB，会把真正的 GC 历史挤出去）；
  # 要看停顿抖动时用 HARNESS_JAVA_OPTS_EXTRA="-Xlog:safepoint:file=$HOME/.harness/logs/safe.log" 单独加。
   "-Xlog:gc*:file=$HARNESS_LOG_DIR/gc-%t.log:time,uptime,level,tags:filecount=5,filesize=20m"
   # JFR 常开（default 配置实测 <1% CPU）：GC/分配/锁竞争/IO/safepoint/线程 全量可回放。
   # 为什么开：本机只有 2 核，真出事时再挂 arthas/jstack 现场早没了；录像留在盘上是唯一
   #   「事后还能看当时在干什么」的低成本手段（比默认开着 -Xlog:safepoint 便宜得多）。
   # 读法：harness-j-log jfr；或直接 jfr summary / jfr print $HARNESS_LOG_DIR/serve.jfr。
   # 注意 disk=true 只按 chunk 落盘：空闲进程可能几十分钟文件仍是 0 字节（数据还在内存缓冲里，没丢）。
   #   要当场取证用 `jcmd <pid> JFR.dump name=harness-serve filename=/tmp/x.jfr`（实测 56s 录像 540KB）；
   #   dump-on-exit=true 让正常退出（含 SIGTERM 走 shutdown hook 的那类）把缓冲写回 serve.jfr。
   # 已知边界：JDK 21 的 JFR 没有 jdk.VirtualThreadPin 事件（JDK 24 才有），虚拟线程钉载体
   #   仍要 HARNESS_JAVA_OPTS_EXTRA="-Djdk.tracePinnedThreads=full" 单独排障。
   # 关掉：本行删掉即可；JFR 只在 serve 开，短命令进程不值得付启动期开销。
   "-XX:StartFlightRecording=name=harness-serve,settings=default,disk=true,dump-on-exit=true,maxsize=64m,maxage=24h,filename=$HARNESS_LOG_DIR/serve.jfr"
)

# ---- 一次性/前台命令（run/sessions/bench/deps/compact…）：只活几秒，省 CPU 与启动耗时优先 ----
HARNESS_OPTS_CLI=(
  -Xms32m -Xmx256m
  -XX:MaxMetaspaceSize=128m
  -XX:ReservedCodeCacheSize=64m
  -XX:+UseSerialGC              # 不额外起 4 条 GC 线程；双核上纯赚（进程短，稳态吞吐无所谓）
  -XX:TieredStopAtLevel=1       # 只跑 C1，省掉 profile 阶段的 CPU
  -Xshare:auto                  # 用平台 CDS 减少 JDK 类加载。注意别写 -Xshare:on：本机 Temurin 21 报
                                # "Unable to map shared spaces" 后直接拒绝启动（archive 映射失败要能降级，不能失败得起不来）
  # 崩溃现场与 serve 同归 $HARNESS_LOG_DIR：CLI 档位原先没这两项，JVM 崩溃日志/heap dump 会掉进 cwd
  #   （＝Agent 工作区＝git 仓库），与给 serve 配 ErrorFile 的理由一致。短进程不开 GC 日志与 JFR。
  "-XX:ErrorFile=$HARNESS_LOG_DIR/hs_err_cli_pid%p.log"
  -XX:+HeapDumpOnOutOfMemoryError "-XX:HeapDumpPath=$HARNESS_LOG_DIR"
)


# 用法：harness_jvm_opts serve|cli → 结果放进数组 HARNESS_JVM_OPTS
#   顺序即优先级：NET 属性 → 模式默认（或 HARNESS_JAVA_OPTS 整套替换）→ HARNESS_JAVA_OPTS_EXTRA（同 -D 后者赢）
harness_jvm_opts() {
  local mode="${1:-cli}" _s _wasf=0 _a
  case "$-" in *f*) _wasf=1 ;; esac
  HARNESS_JVM_OPTS=()
  if [ -n "${HARNESS_JAVA_OPTS:-}" ]; then
    _s="$HARNESS_JAVA_OPTS"                       # 整套替换（含 NET），完全自带
  else
    _s="${HARNESS_OPTS_NET[*]} "
    if [ "$mode" = serve ]; then _s="$_s${HARNESS_OPTS_SERVE[*]}"; else _s="$_s${HARNESS_OPTS_CLI[*]}"; fi
  fi
  [ -n "${HARNESS_JAVA_OPTS_EXTRA:-}" ] && _s="$_s $HARNESS_JAVA_OPTS_EXTRA"
  set -f                                          # 关通配展开：参数里有 127.* / [::1] / *.aliyuncs.com
  # shellcheck disable=SC2206
  _a=($_s)
  [ "$_wasf" = 1 ] || set +f
  HARNESS_JVM_OPTS=("${_a[@]}")
  harness_probe_opt "$mode"
}

# ---- 进程自述探针（d-impl/harness-probe-agent）----
# 只挂 -javaagent，不改任何业务代码：探针靠 MXBean 只读采样、认领崩溃现场（落位规则见 CR-11）。
# jar 不存在就静默跳过 —— 与 -Xshare:auto 同理：观测件绝不能把进程挡在门外。
# 摘除方式（三选一，效果递减）：HARNESS_PROBE=off ／ 删本函数调用 ／ 删 d-impl/harness-probe-agent 目录。
harness_probe_opt() {
  local mode="$1" sw="${HARNESS_PROBE:-serve}" jar fd
  case "$sw" in off|0|no|false) return 0 ;; esac
  # 默认只在常驻 serve 上挂（一次性命令活几秒，起线程不划算）；HARNESS_PROBE=on 才全开。
  if [ "$sw" != "on" ] && [ "$sw" != "1" ] && [ "$mode" != "serve" ]; then return 0; fi
  jar="${HARNESS_PROBE_JAR:-${HARNESS_J_HOME:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)}/d-impl/harness-probe-agent/target/harness-probe-agent-0.1.0-SNAPSHOT.jar}"
  if [ ! -f "$jar" ]; then
    [ "${HARNESS_PROBE_VERBOSE:-0}" = "1" ] && echo "[probe] 未挂载：找不到 $jar" >&2
    return 0
  fi
  fd=$(ulimit -n 2>/dev/null || true)             # macOS/Linux 的 fd 上限（软限才是会被撞到的那个）
  case "$fd" in ''|*[!0-9]*) fd=0 ;; esac
  HARNESS_JVM_OPTS+=("-javaagent:$jar=mode=$mode,dir=$HARNESS_LOG_DIR" "-Dharness.probe.fdmax=$fd")
}
