package dev.harnessj.probe.agent;

import dev.harnessj.probe.ProbeDefaults;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 未捕获异常的兜底记录（进程级最后一道日志）。
 *
 * <p>为什么必须有：全工程原先零处 {@code setUncaughtExceptionHandler}，而虚拟线程默认处理器只是把裸栈
 * 打到 {@code System.err}——没有级别、没有 logger 名、没有会话归属，OOM/StackOverflow 逃逸后
 * 只剩一行 {@code java.lang.OutOfMemoryError: Java heap space} 的孤儿。这里补的是「谁、在哪个线程、
 * 什么类型、第几帧」的结构化一条，且<b>继续调用原处理器</b>（不改变既有行为：{@code RunLog} 的 tee
 * 仍会把裸栈收进会话日志）。
 *
 * <p>两道封顶：同一（异常类 + 顶部帧）在 {@link ProbeDefaults#DEF_UEH_DEDUPE_SEC} 秒内只报一次；
 * 总量不超过 {@link ProbeDefaults#DEF_UEH_MAX} 条——真失控时探针不能成为压死进程的最后一个线程。
 */
final class Ueh {

    private static final Map<String, Long> SEEN = new ConcurrentHashMap<>();
    private static final AtomicInteger REPORTED = new AtomicInteger();

    private Ueh() {
    }

    static void install(ProbeLog log) {
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                report(log, t, e);
            } catch (Throwable probeBroke) {
                // 连记异常都失败（多半是 OOM 二次事故）：只能闭嘴
            } finally {
                if (previous != null) previous.uncaughtException(t, e);
            }
        });
    }

    private static void report(ProbeLog log, Thread t, Throwable e) {
        StackTraceElement[] frames = e.getStackTrace();
        String top = frames.length > 0 ? frames[0].getClassName() + '.' + frames[0].getMethodName() : "?";
        String kind = e.getClass().getName() + '@' + top;
        long now = System.currentTimeMillis();
        Long last = SEEN.get(kind);
        if (last != null && now - last < ProbeDefaults.DEF_UEH_DEDUPE_SEC * 1000L) return;
        if (REPORTED.incrementAndGet() > ProbeDefaults.DEF_UEH_MAX) {
            if (REPORTED.get() == ProbeDefaults.DEF_UEH_MAX + 1) {
                log.warn("未捕获异常已达上限 " + ProbeDefaults.DEF_UEH_MAX + " 条，后续只计数不再输出");
            }
            return;
        }
        SEEN.put(kind, now);
        boolean fatal = e instanceof VirtualMachineError || e instanceof ThreadDeath || e instanceof LinkageError;
        log.write(fatal ? "ERROR" : "ERROR ", "uncaught thread=" + nameOf(t)
                + " type=" + e.getClass().getName()
                + " msg=" + ProbeLog.brief(e.getMessage())
                + " at=" + top + " frames=" + frames.length
                + (fatal ? " [JVM 级错误，进程可能已不可靠]" : "")
                + " 已报=" + REPORTED.get() + "/" + ProbeDefaults.DEF_UEH_MAX);
        log.stack(e, fatal ? 60 : 24);
    }

    private static String nameOf(Thread t) {
        if (t == null) return "(null)";
        String n = t.getName();
        // 虚拟线程默认不命名，这里显式标注出来，免得日志里出现看不懂的空白
        return (n == null || n.isBlank() ? "(未命名" + (t.isVirtual() ? "·虚拟" : "·平台") + "线程)" : n)
                + (t.isVirtual() ? "/virt" : "/plat");
    }
}
