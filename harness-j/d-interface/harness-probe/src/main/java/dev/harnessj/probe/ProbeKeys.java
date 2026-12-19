package dev.harnessj.probe;

/**
 * 体检快照的字段名（唯一真源）。
 *
 * <p>为什么要有这个类：探针写、`harness-j-log.sh probe` 读、README 里举例，三处必须同名，否则改个字段名
 * 就等于悄悄改掉一个对外可见的观测口径（CR-1.4「可 grep 的稳定关键字」）。新增字段在这里加常量，
 * 命名规则：小驼峰、单位后缀显式（{@code Sec}/{@code Millis}/{@code Bytes}/{@code Ratio}）。
 *
 * <p>{@code *Ratio} 一律是 0~1 的小数（不是百分号），便于比较与前端上色。
 */
public final class ProbeKeys {

    // ---- 身份与时序 ----
    public static final String PID = "pid";
    public static final String MODE = "mode";
    public static final String OBSERVED_AT = "observedAt";
    public static final String UPTIME_SEC = "uptimeSec";
    public static final String TICKS = "ticks";

    // ---- 堆 ----
    public static final String HEAP_USED = "heapUsed";
    public static final String HEAP_COMMITTED = "heapCommitted";
    public static final String HEAP_MAX = "heapMax";
    public static final String HEAP_RATIO = "heapRatio";
    public static final String NON_HEAP_USED = "nonHeapUsed";

    // ---- 元空间 / 代码缓存（都在 -XX:Max* 封顶之下，逼近上限是 native 侧唯一的早期信号）----
    public static final String META_USED = "metaUsed";
    public static final String META_MAX = "metaMax";
    public static final String META_RATIO = "metaRatio";
    /** 压缩类空间单独报：它的上限由 CompressedClassSpaceSize 管，与 MaxMetaspaceSize 不是一个池。 */
    public static final String CC_USED = "ccUsed";
    public static final String CODE_USED = "codeUsed";
    public static final String CODE_MAX = "codeMax";
    public static final String CODE_RATIO = "codeRatio";

    // ---- 堆外（-XX:MaxDirectMemorySize 的真实用量只能从 BufferPool MBean 看）----
    public static final String DIRECT_USED = "directUsed";
    public static final String DIRECT_CAPACITY = "directCapacity";
    public static final String DIRECT_BUFFERS = "directBuffers";
    public static final String MAPPED_USED = "mappedUsed";
    public static final String MAPPED_BUFFERS = "mappedBuffers";

    // ---- 线程（虚拟线程只在挂载中可见，所以 virt 数是下界，文档要写清）----
    public static final String THREADS = "threads";
    public static final String THREADS_DAEMON = "threadsDaemon";
    public static final String THREADS_PEAK = "threadsPeak";
    public static final String THREADS_STARTED = "threadsStarted";

    // ---- GC（count/millis 是进程累计值；delta 由探针自己算，供「这一轮到底花了多少」判断）----
    public static final String GC_YOUNG = "gcYoungCount";
    public static final String GC_YOUNG_MS = "gcYoungMillis";
    public static final String GC_FULL = "gcFullCount";
    public static final String GC_FULL_MS = "gcFullMillis";
    public static final String GC_COST_RATIO = "gcCostRatio";

    // ---- CPU / 负载 ----
    public static final String CPU_CORES = "cpuCores";
    public static final String CPU_PROCESS = "cpuProcessRatio";
    public static final String LOAD_AVERAGE = "loadAverage";

    // ---- 文件与类 ----
    public static final String FD_COUNT = "fdCount";
    public static final String FD_MAX = "fdMax";
    public static final String CLASSES_LOADED = "classesLoaded";

    // ---- JVM 侧产物（有没有在录、崩过没有）----
    public static final String JFR = "jfr";
    public static final String GC_LOG = "gcLog";
    public static final String CRASH_FILES = "crashFiles";
    public static final String CRASH_BYTES = "crashBytes";

    // ---- 探针自身 ----
    public static final String SOURCES = "sources";
    public static final String LOG_BYTES = "probeLogBytes";
    public static final String ALARM_COUNT = "alarms";

    private ProbeKeys() {
    }
}
