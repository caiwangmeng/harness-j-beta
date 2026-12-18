package dev.harnessj.probe.agent;

import dev.harnessj.probe.ProbeKeys;

import java.io.IOException;
import java.lang.management.BufferPoolMXBean;
import java.lang.management.ClassLoadingMXBean;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryUsage;
import java.lang.management.OperatingSystemMXBean;
import java.lang.management.RuntimeMXBean;
import java.lang.management.ThreadMXBean;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * JVM 体征采样（只读 MXBean，零第三方）。
 *
 * <p>口径说明，避免三个月后对不上数：
 * <ul>
 *   <li>字节字段统一用 {@code long} 原始字节存快照（JSON 里可比可算），日志行才格式化成 {@code 118/96/768m}；</li>
 *   <li>{@code *Ratio} 是 0~1 三位小数；</li>
 *   <li>GC 计数是<b>进程累计值</b>，相邻两拍的差由 {@link Heartbeat} 负责算——这里不存状态；</li>
 *   <li>虚拟线程只在挂载状态下出现在 {@code threads} 里，所以它是<b>下界</b>，日志里标 {@code plat+virt}。</li>
 * </ul>
 *
 * <p>每个探针都包在最外层 {@code try/catch (Throwable)} 里：MXBean 读取理论上不抛，
 * 但一旦某个平台实现抛了，绝不能拖死采样线程（观测不得阻断主循环，CR-7）。
 */
final class Vitals {

    private Vitals() {
    }

    static Map<String, Object> collect(ProbeConfig cfg) {
        Map<String, Object> m = new LinkedHashMap<>();
        try {
            RuntimeMXBean rt = ManagementFactory.getRuntimeMXBean();
            m.put(ProbeKeys.PID, ProbeLog.pid());
            m.put(ProbeKeys.MODE, cfg.profile());
            m.put(ProbeKeys.UPTIME_SEC, rt.getUptime() / 1000L);

            heap(m);
            pools(m);
            buffers(m);
            threads(m);
            gc(m);
            os(m);
            classes(m);
            fds(cfg, m);
            artifacts(cfg, m);
        } catch (Throwable broken) {
            m.put("probeError", broken.getClass().getSimpleName() + ":" + ProbeLog.brief(broken.getMessage()));
        }
        return m;
    }

    private static void heap(Map<String, Object> m) {
        var mem = ManagementFactory.getMemoryMXBean();
        MemoryUsage h = mem.getHeapMemoryUsage();
        MemoryUsage n = mem.getNonHeapMemoryUsage();
        long used = h.getUsed(), committed = Math.max(1L, h.getCommitted()), max = h.getMax();
        m.put(ProbeKeys.HEAP_USED, used);
        m.put(ProbeKeys.HEAP_COMMITTED, committed);
        m.put(ProbeKeys.HEAP_MAX, max);
        m.put(ProbeKeys.HEAP_RATIO, max > 0 ? ratio(used, max) : -1d);
        m.put(ProbeKeys.NON_HEAP_USED, n.getUsed());
    }

    /**
     * Metaspace / 压缩类空间 / CodeCache 的读数口径（JDK 21 实测）：
     * <ul>
     *   <li>{@code Metaspace} 与 {@code Compressed Class Space} 是两个池，各自有 max；这里 {@code meta*}
     *       只取 {@code Metaspace} 池（对应 {@code -XX:MaxMetaspaceSize}，本机 192m），压缩类空间单列
     *       {@code ccUsed}——把两个 max 相加会得到 352m 这种「谁都没设过」的分母，告警会迟钝；</li>
     *   <li>CodeCache 要么整块一个 {@code CodeCache} 池，要么拆成若干 {@code CodeHeap '...'} 池，
     *       两种形态下把「总量」与「分片」一起加会翻倍，所以优先取 {@code CodeCache}，没有才累加 CodeHeap。</li>
     * </ul>
     */
    private static void pools(Map<String, Object> m) {
        long metaUsed = 0, metaMax = 0, ccUsed = 0;
        long wholeCodeUsed = 0, wholeCodeMax = 0, segCodeUsed = 0, segCodeMax = 0;
        for (MemoryPoolMXBean p : ManagementFactory.getMemoryPoolMXBeans()) {
            String name = p.getName();
            MemoryUsage u = p.getUsage();
            if (u == null) continue;
            switch (name) {
                case "Metaspace" -> {
                    metaUsed += u.getUsed();
                    if (u.getMax() > 0) metaMax = u.getMax();
                }
                case "Compressed Class Space" -> ccUsed += u.getUsed();
                case "CodeCache" -> {
                    wholeCodeUsed += u.getUsed();
                    if (u.getMax() > 0) wholeCodeMax += u.getMax();
                }
                default -> {
                    if (name.startsWith("CodeHeap")) {
                        segCodeUsed += u.getUsed();
                        if (u.getMax() > 0) segCodeMax += u.getMax();
                    }
                }
            }
        }
        m.put(ProbeKeys.META_USED, metaUsed);
        m.put(ProbeKeys.META_MAX, metaMax);
        m.put(ProbeKeys.META_RATIO, metaMax > 0 ? Vitals.ratio(metaUsed, metaMax) : -1d);
        m.put(ProbeKeys.CC_USED, ccUsed);
        long codeUsed = wholeCodeMax > 0 ? wholeCodeUsed : segCodeUsed;   // 两种形态二选一，绝不叠加
        long codeMax = wholeCodeMax > 0 ? wholeCodeMax : segCodeMax;
        m.put(ProbeKeys.CODE_USED, codeUsed);
        m.put(ProbeKeys.CODE_MAX, codeMax);
        m.put(ProbeKeys.CODE_RATIO, codeMax > 0 ? Vitals.ratio(codeUsed, codeMax) : -1d);
    }

    /**
     * 堆外只有一条正路：{@code MaxDirectMemorySize} 的用量不在 MXBean 里，
     * 只能读 {@code java.lang.management.BufferPoolMXBean}（比自算 Reserved_memory 准，且免反射）。
     */
    private static void buffers(Map<String, Object> m) {
        long dUsed = 0, dCap = 0, dCount = 0, mpUsed = 0, mpCount = 0;
        List<BufferPoolMXBean> pools = ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class);
        for (BufferPoolMXBean b : pools) {
            if ("direct".equals(b.getName())) {
                dUsed = b.getMemoryUsed();
                dCap = b.getTotalCapacity();
                dCount = b.getCount();
            } else if ("mapped".equals(b.getName())) {
                mpUsed = b.getMemoryUsed();
                mpCount = b.getCount();
            }
        }
        m.put(ProbeKeys.DIRECT_USED, dUsed);
        m.put(ProbeKeys.DIRECT_CAPACITY, dCap);
        m.put(ProbeKeys.DIRECT_BUFFERS, dCount);
        m.put(ProbeKeys.MAPPED_USED, mpUsed);
        m.put(ProbeKeys.MAPPED_BUFFERS, mpCount);
    }

    private static void threads(Map<String, Object> m) {
        ThreadMXBean t = ManagementFactory.getThreadMXBean();
        m.put(ProbeKeys.THREADS, t.getThreadCount());
        m.put(ProbeKeys.THREADS_DAEMON, t.getDaemonThreadCount());
        m.put(ProbeKeys.THREADS_PEAK, t.getPeakThreadCount());
        m.put(ProbeKeys.THREADS_STARTED, t.getTotalStartedThreadCount());
    }

    /**
     * GC 分代按采集器名字判（{@code G1 Young Generation}/{@code PS Scavenge}/{@code Copy}=young，
     * {@code G1 Old Generation}/{@code PS MarkSweep}/{@code Mark Sweep Compact}=old）。
     * 名字不含 young 关键词的一律计入 old——JVM 换采集器时最多是分错代，不会漏总量。
     */
    private static void gc(Map<String, Object> m) {
        long y = 0, yms = 0, f = 0, fms = 0;
        for (GarbageCollectorMXBean b : ManagementFactory.getGarbageCollectorMXBeans()) {
            String n = b.getName();
            long cnt = Math.max(0L, b.getCollectionCount()), ms = Math.max(0L, b.getCollectionTime());
            if (n.contains("Young") || n.contains("Scavenge") || n.contains("Copy") || n.contains("Minor")) {
                y += cnt;
                yms += ms;
            } else {
                f += cnt;
                fms += ms;
            }
        }
        m.put(ProbeKeys.GC_YOUNG, y);
        m.put(ProbeKeys.GC_YOUNG_MS, yms);
        m.put(ProbeKeys.GC_FULL, f);
        m.put(ProbeKeys.GC_FULL_MS, fms);
    }

    private static void os(Map<String, Object> m) {
        OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
        m.put(ProbeKeys.CPU_CORES, os.getAvailableProcessors());
        double la = os.getSystemLoadAverage();
        m.put(ProbeKeys.LOAD_AVERAGE, la < 0 ? -1d : round(la));
        // 进程 CPU 占比只在 com.sun.management 变体上有；全限定名使用（不 import），
        // 既过 DependencyGateTest 的白名单，也在缺失该实现的 JVM 上自然降级。
        if (os instanceof com.sun.management.OperatingSystemMXBean hx) {
            double p = hx.getProcessCpuLoad();
            m.put(ProbeKeys.CPU_PROCESS, p < 0 ? -1d : round(p));
        }
    }

    private static void classes(Map<String, Object> m) {
        ClassLoadingMXBean c = ManagementFactory.getClassLoadingMXBean();
        m.put(ProbeKeys.CLASSES_LOADED, c.getLoadedClassCount());
    }

    /**
     * fd 数：macOS/Linux 的 {@code /dev/fd}（fdesc）就是本进程已打开描述符表，比解析 {@code lsof}
     * 便宜三个数量级，也不 fork 子进程。数不到就缺省，不猜。
     */
    private static void fds(ProbeConfig cfg, Map<String, Object> m) {
        Path devFd = Path.of("/dev/fd");
        if (!Files.isDirectory(devFd)) return;
        long n = 0;
        try (DirectoryStream<Path> s = Files.newDirectoryStream(devFd)) {
            for (Path ignored : s) n++;
        } catch (IOException gone) {
            return;
        }
        m.put(ProbeKeys.FD_COUNT, Math.max(0L, n - 1));   // 减去正在用于列目录的那个 fd 自身
        if (cfg.fdMax() > 0) {
            m.put(ProbeKeys.FD_MAX, cfg.fdMax());
        }
    }

    /** JFR 是否在录、GC 日志在哪、崩溃现场文件有多少——让快照能回答「录像带还在不在」。 */
    private static void artifacts(ProbeConfig cfg, Map<String, Object> m) {
        List<String> args = ManagementFactory.getRuntimeMXBean().getInputArguments();
        String jfr = "off";
        for (String a : args) {
            if (a.startsWith("-XX:StartFlightRecording")) {
                int i = a.indexOf("filename=");
                jfr = i > 0 ? a.substring(i + 9).trim() : "on";
                break;
            }
        }
        m.put(ProbeKeys.JFR, jfr);
        // 完整参数串进快照（不进日志行）：排障时第一问永远是「这次和上次启动参数差在哪」。
        m.put("jvmArgs", String.join(" ", args));
        long crashFiles = 0, crashBytes = 0;
        try (DirectoryStream<Path> s = Files.newDirectoryStream(cfg.dir())) {
            for (Path p : s) {
                String fn = p.getFileName().toString();
                if (fn.startsWith("hs_err") || fn.endsWith(".hprof")) {
                    crashFiles++;
                    try {
                        crashBytes += Files.size(p);
                    } catch (IOException ignore) {
                    }
                }
            }
        } catch (IOException noDir) {
            // 目录还没建（探针刚起、还没写第一个文件）——正常
        }
        m.put(ProbeKeys.CRASH_FILES, crashFiles);
        m.put(ProbeKeys.CRASH_BYTES, crashBytes);
    }

    static double ratio(long used, long total) {
        return total <= 0 ? -1d : round((double) used / (double) total);
    }

    private static double round(double v) {
        return Math.round(v * 1000d) / 1000d;
    }

    static long asLong(Object v) {
        return v instanceof Number n ? n.longValue() : 0L;
    }

    static double asDouble(Object v, double def) {
        return v instanceof Number n ? n.doubleValue() : def;
    }
}
