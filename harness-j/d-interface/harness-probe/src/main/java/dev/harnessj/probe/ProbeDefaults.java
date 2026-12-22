package dev.harnessj.probe;

/**
 * 探针的默认值与命名常量（契约层持有，实现方与文档共用同一口径）。
 *
 * <p>这是 CR-5「常量集中在 harness-common」的<b>有意例外</b>：{@code d-impl/harness-probe-agent} 必须能
 * 被整层摘除，摘掉之后「字段叫什么、开关是什么、阈值多少」这些对外口径仍需有唯一真源，否则文档与
 * {@code harness-j-log.sh probe} 会各说各话。故常量随契约走，实现方只读不定义。
 *
 * <p>本机基线（见 {@code bin/jvm-opts.sh} 头）：2核4线程 / 8GB / serve 档 {@code -Xmx768m -XX:SoftMaxHeapSize=384m}
 * {@code -XX:MaxMetaspaceSize=192m -XX:MaxDirectMemorySize=128m}。阈值按「值得人看一眼」定，不按「出事了」定。
 */
public final class ProbeDefaults {

    // ---- 标识 ----
    /** 专线 logger 名：可单独 {@code HARNESS_LOG=dev.harnessj.probe=warn} 闭嘴或提级。 */
    public static final String LOGGER = "dev.harnessj.probe";
    /** 唯一的采样线程名（平台线程、daemon）。 */
    public static final String THREAD_NAME = "harness-probe";

    // ---- 开关（实现方按 系统属性 > 环境变量 顺序取，与 Levels.java 同风格）----
    /** {@code off} 全关；{@code serve}（默认）仅常驻进程；{@code on} 含一次性命令。 */
    public static final String ENV_MODE = "HARNESS_PROBE";
    public static final String PROP_MODE = "harness.probe.mode";
    public static final String MODE_OFF = "off";
    public static final String MODE_SERVE = "serve";
    public static final String MODE_ON = "on";
    public static final String DEF_MODE = MODE_SERVE;

    public static final String ENV_INTERVAL = "HARNESS_PROBE_INTERVAL";
    public static final String PROP_INTERVAL = "harness.probe.interval";
    /** 常驻：60s 一条，长跑一天 ≈ 1.4k 条，噪声可接受且能看清趋势。 */
    public static final int DEF_INTERVAL_SERVE_SEC = 60;
    /** 一次性命令：不周期报（进程只活几秒），只出启动横幅。 */
    public static final int DEF_INTERVAL_CLI_SEC = 0;

    public static final String ENV_DIR = "HARNESS_PROBE_DIR";
    public static final String PROP_DIR = "harness.probe.dir";

    // ---- 产物 ----
    /** 体征快照（原子覆盖，供 harness-j-log.sh probe / 脚本读；进程死了文件还在）。 */
    public static final String SNAPSHOT_FILE = "probe.json";
    /** 进程级自述日志 {@code probe-<pid>.log}。刻意不走日志门面：门面在 RunLog.install() 之后才绑流， */
    /** premain 阶段写门面会把整个进程的日志从会话文件里摘出去（见 CR-11.2 与 README「日志在哪里」）。 */
    public static final String LOG_PREFIX = "probe-";
    public static final String LOG_SUFFIX = ".log";
    /** 自述日志超此值时轮转一次（.1 覆盖），避免探针自己把磁盘写满——被观测者不该成为故障源。 */
    public static final long DEF_LOG_MAX_BYTES = 4L * 1024 * 1024;

    // ---- 告警水位（越过才插队打 WARN，且同源一次性化）----
    public static final double DEF_HEAP_WARN_RATIO = 0.70;
    public static final double DEF_HEAP_CRIT_RATIO = 0.85;
    /** committed 长期显著高于 used ＝ SoftMax/uncommit 没起作用，内存没还给系统。 */
    public static final double DEF_COMMIT_IDLE_WARN_RATIO = 3.0;
    public static final double DEF_META_WARN_RATIO = 0.85;
    public static final double DEF_CODE_WARN_RATIO = 0.90;
    public static final double DEF_DIRECT_WARN_RATIO = 0.80;
    public static final double DEF_FD_WARN_RATIO = 0.80;
    /** 相邻两拍之间 GC 停顿占墙钟比例。本机 2 核，超 10% 就属于"在忙着回收而不是干活"。 */
    public static final double DEF_GC_COST_WARN_RATIO = 0.10;

    // ---- 「变化才打」的最小差异（避免 60s 一条复读机）----
    public static final double DEF_QUIET_HEAP_DELTA = 0.05;   // used/max 变化 <5% 且无水位事件 → 静默
    public static final int DEF_QUIET_TICKS = 10;             // 但最长每 10 拍仍打一条，证明进程还活着

    // ---- 收尾 ----
    /** 退出钩子的总预算：超时直接放弃，绝不能让 harness-j-stop.sh 从 kill 升级到 kill -9。 */
    public static final long DEF_EXIT_GRACE_MS = 200;

    /**
     * 「核心落库收尾正在进行」的系统属性开关（跨层<b>约定</b>，不是依赖）。
     *
     * <p>要解决的问题（实测）：shutdown hook 之间是<b>并发启动</b>的、先后不可控。
     * 探针的 {@code ExitReport} 在自己的 hook 里会反射调 {@code Logs.shutdown()} 收尾
     * log4j2 的 bufferedIO；而核心的 flush 序列要到最后一步 {@code log-backend} 才关后端，
     * 中间的 {@code store-checkpoint} 还要打卡checkpoint 的日志。两者撞上 →
     * 日志被探针提前关掉，"回放了多少字节"这条留痕整段消失（表现：库里有 process_exit 事件，
     * 结构化日志里却查不到任何 flush 记录，像没做收尾）。
     *
    /** 上述属性的取值：日志后端的关闭由核心负责。 */
    public static final String LOG_OWNER_CORE = "core";

    /**
     * 「日志后端归谁关」的系统属性键（跨层<b>约定</b>，不是依赖）。
     *
     * <p>要解决的问题（实测）：shutdown hook 之间是<b>并发启动</b>的、先后不可控。
     * 探针的 {@code ExitReport} 会在自己的 hook 里反射调 {@code Logs.shutdown()} 收尾
     * log4j2 的 bufferedIO；而核心的 flush 序列要走到 {@code log-backend} 那一步才关后端，
     * 中间的 {@code store-checkpoint} 还要打卡checkpoint 的留痕。两者撞上 →
     * 日志被探针提前关掉，"回放了 280KB 进主库"这类证据整段消失
     * （现象：库里有 process_exit 事件行，结构化日志里却查不到任何 flush 记录，像没做收尾）。
     *
     * <p>解法是<b>交权</b>而不是加等待：核心在装配时把本键置为 {@link #LOG_OWNER_CORE}，
     * 探针看到就让路（自己不再调 {@code Logs.shutdown()}）。不引入时序依赖，
     * 因此探针那条 200ms 的收尾预算也无需调整。
     *
     * <p>为什么用系统属性而不是让探针调核心的 flush：CR-11.2 禁止核心 import d-impl，
     * 探针 jar 也绝不能反向 compile 核心模块（它是 -javaagent 挂载的可摘除件）。
     * 键名登记在契约层，核心侧的同名字面量由 harness-cli 的 {@code FlushOwnershipTest} 钉住一致。
     */
    public static final String PROP_LOG_OWNER = "harness.log.owner";
    /** 崩溃现场认领的回看窗口：比本进程启动时间更早的不算「上次崩的」。 */
    public static final String CRASH_GLOB_HSERR = "hs_err";
    public static final String CRASH_GLOB_HPROF = ".hprof";

    /** 未捕获异常的同源去重窗口（同一 throwable 类+首帧，N 秒内只打一次全栈）。 */
    public static final long DEF_UEH_DEDUPE_SEC = 300;
    /** 未捕获异常最多打几条全栈（真失控时靠这个封顶）。 */
    public static final int DEF_UEH_MAX = 20;

    private ProbeDefaults() {
    }
}
