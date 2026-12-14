# harness-j —— JVM 参数装配（被 bin/harness-j 与 config/harness.sh source；bash 3.2 兼容）
# 本机基线：macOS 12.7 x86_64 / i5-5257U 2核4线程 / 8GB（实测空闲 174MB、swap 剩 474MB）
#           Temurin 21.0.13.1；空载 serve 进程 RSS 54MB、committed 堆 26MB、YGC 80 次 0.36s、FGC 0。
# 无参启动时 JVM ergonomics 默认给 MaxHeapSize=物理内存1/4=2G，对本机偏大 → 下面显式封顶并让堆可归还。
#
# 覆盖方式（写进 config/harness.conf 即可，脚本 set -a source 它）：
#   HARNESS_JAVA_OPTS="..."       整套替换当前模式的默认参数（自计时用；务必放在 -jar 之前，本脚本已保证）
#   HARNESS_JAVA_OPTS_EXTRA="..." 在默认参数后追加（推荐：加 -Djdk.tracePinnedThreads=full 之类排障项）
# 排障项默认不开：tracePinnedThreads 有可观开销，NativeMemoryTracking 有 5% 左右 native 开销。

HARNESS_TMP_DIR="${HARNESS_TMP_DIR:-$HOME/.harness/tmp}"     # sqlite-jdbc 解 libsqlitejdbc.dylib 的地方
HARNESS_LOG_DIR="${HARNESS_LOG_DIR:-$HOME/.harness/logs}"    # GC 日志 / heap dump / hs_err
mkdir -p "$HARNESS_TMP_DIR" "$HARNESS_LOG_DIR" 2>/dev/null
# RunLog 的会话日志现在落在 $HARNESS_TMP_DIR/harness/logs，系统不再回收 → 本地按天数收（0=关）
HARNESS_TMP_KEEP_DAYS="${HARNESS_TMP_KEEP_DAYS:-14}"
if [ "$HARNESS_TMP_KEEP_DAYS" -gt 0 ] 2>/dev/null && [ -d "$HARNESS_TMP_DIR/harness/logs" ]; then
  find "$HARNESS_TMP_DIR/harness/logs" -name 'harness-*.log' -type f \
       -mtime +"$HARNESS_TMP_KEEP_DAYS" -delete 2>/dev/null
fi

# ---- 两类模式共用的系统属性 ----
# java.io.tmpdir / org.sqlite.tmpdir：/tmp 里 3 天未访问的文件会被 macOS 清理，而常驻 serve 常常跑上旬，
#   重连 SQLite 或新建会话时会取不到已删的 native 库。钉到自己目录。
#   副作用：RunLog 把会话运行日志写到 <java.io.tmpdir>/harness/logs（见 cli/RunLog.java:46），
#   挪出 /tmp 后系统不会再清 → 下面自己按保留天数收，避免无声涨盘。
# stdout/stderr.encoding：本机 native.encoding 已是 UTF-8，但 nohup 落盘 / LANG=C 场景会变 ANSI，中文转 '?'。
# user.timezone：与 harness-j-log db 里 sqlite datetime(...,'localtime') 的口径对齐。
# http.nonProxyHosts：macOS 的 JDK 启动即读系统代理（实测 https.proxyHost=127.0.0.1:7897，
#   ProxySelector 对 *.aliyuncs.com 返回该代理）。让国内模型网关直连：少一跳、避免代理软件退出后
#   常驻进程仍拿着旧代理把 LLM 调用全打死；localhost 是防止自调用 /api 被代理。
# jdk.httpclient.keepalive.timeout：默认 1200s，网关空闲断链后池里留陈旧连接，表现为「首次调用 reset、
#   重试才成功」，而 RetryPolicy(最多 10 次) 会把它掩盖成偶发慢。
HARNESS_OPTS_NET=(
  "-Djava.io.tmpdir=$HARNESS_TMP_DIR"
  "-Dorg.sqlite.tmpdir=$HARNESS_TMP_DIR"
  "-Duser.timezone=Asia/Shanghai"
  -Dstdout.encoding=UTF-8
  -Dstderr.encoding=UTF-8
  '-Dhttp.nonProxyHosts=localhost|127.*|[::1]|*.aliyuncs.com'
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
  -XX:+ExitOnOutOfMemoryError   # 半死不活的 serve 会占着端口，让 bin/harness-j 误判「已在运行」并打开打不开的页面
  "-XX:ErrorFile=$HARNESS_LOG_DIR/hs_err_pid%p.log"  # 默认写 cwd（＝Agent 工作区＝git 仓库），崩溃日志会污染 git status
  # GC 日志：轮转 5×20MB。刻意不带 safepoint（本机 2s 就一条 Cleanup，一天十几 MB，会把真正的 GC 历史挤出去）；
  # 要看停顿抖动时用 HARNESS_JAVA_OPTS_EXTRA="-Xlog:safepoint:file=$HOME/.harness/logs/safe.log" 单独加。
  "-Xlog:gc*:file=$HARNESS_LOG_DIR/gc-%t.log:time,uptime,level,tags:filecount=5,filesize=20m"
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
}
