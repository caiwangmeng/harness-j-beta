package dev.harnessj.probe.agent;

import dev.harnessj.probe.ProbeDefaults;
import dev.harnessj.probe.ProbeKeys;
import dev.harnessj.probe.ProbeRegistry;
import dev.harnessj.probe.ProbeSource;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 周期心跳：一拍 = 采 JVM 体征 + 收核心注册的源 + 判水位 + （按需）打一条 + 覆盖快照文件。
 *
 * <p>为什么默认 60s 且「没变化就不打」：本机 2 核、8GB，GC 日志已经因为同样的理由刻意不带 safepoint
 * （{@code bin/jvm-opts.sh}）。复读机式的心跳会把真正的告警挤掉，所以默认静默、越水位才插队，
 * 但最长每 {@link ProbeDefaults#DEF_QUIET_TICKS} 拍仍打一条——「活着」本身也要有证据。
 *
 * <p>整个循环包 {@code catch (Throwable)}：采样线程一旦退出，进程就再没有自述了，
 * 这比多打一条错误更严重（CR-7 的一次性化在这里体现为 {@link #failed}）。
 */
final class Heartbeat implements Runnable {

    private static final DateTimeFormatter WALL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final ProbeConfig cfg;
    private final ProbeLog log;
    private final Alarm alarm = new Alarm();
    private final Set<String> failed = new LinkedHashSet<>();
    /** 探针自身故障的同源去重（环节 + 异常类 → 次数）。 */
    private final Map<String, Long> failures = new HashMap<>();

    private Map<String, Object> prev;
    private long prevMs = System.currentTimeMillis();
    private long ticks;
    private long sincePrint;

    Heartbeat(ProbeConfig cfg, ProbeLog log) {
        this.cfg = cfg;
        this.log = log;
    }

    @Override
    public void run() {
        while (true) {
            try {
                Thread.sleep(cfg.intervalSec() * 1000L);
            } catch (InterruptedException stop) {
                return;   // 退出钩子叫醒：安静收工，不留栈
            }
            try {
                tick();
            } catch (Throwable broken) {
                log.write("ERROR", "tick failed: " + broken.getClass().getName() + ": "
                        + ProbeLog.brief(broken.getMessage()));
            }
        }
    }

    private void tick() {
        long now = System.currentTimeMillis();
        long delta = now - prevMs;
        Map<String, Object> cur = Vitals.collect(cfg);
        collectSources(cur);
        cur.put(ProbeKeys.TICKS, ++ticks);
        cur.put(ProbeKeys.OBSERVED_AT, LocalDateTime.now().format(WALL));
        cur.put(ProbeKeys.LOG_BYTES, log.bytes());
        cur.put(ProbeKeys.ALARM_COUNT, alarm.totalFired());

        // 先推进状态再判定：哪怕下面任何一步抛了，下一拍也是干净的（曾有一处 NPE 让心跳永久停摆）。
        Map<String, Object> last = prev;
        prev = cur;
        prevMs = now;
        SnapWriter.write(cfg, cur);

        java.util.List<Alarm.Item> items = List.of();
        try {
            items = alarm.evaluate(cur, last, delta);
        } catch (Throwable broken) {
            noteFailure("alarm", broken);
        }
        for (Alarm.Item it : items) {
            log.write(it.severe() ? "ERROR" : "WARN ", "alarm[" + it.kind() + "] " + it.msg());
        }
        try {
            if (items.isEmpty() && shouldPrint(cur, last)) {
                log.info("vitals " + line(cur));
                sincePrint = 0;
            } else {
                sincePrint++;
            }
        } catch (Throwable broken) {
            noteFailure("vitals", broken);
        }
    }

    /** 同一环节的重复故障只报前几次，避免探针自己变成刷屏源（CR-7）。 */
    private void noteFailure(String where, Throwable broken) {
        long n = failures.merge(where + '@' + broken.getClass().getName(), 1L, Long::sum);
        if (n <= 3 || n % 100 == 0) {
            log.write("ERROR", where + " failed x" + n + ": " + broken.getClass().getName()
                    + ": " + ProbeLog.brief(broken.getMessage()));
        }
    }

    /**
     * 采集核心模块注册的运行时源。名字加前缀避免与 JVM 字段撞车；
     * 单个源炸了只影响它自己（一次性化：同一个源只在首次失败时报）。
     */
    private void collectSources(Map<String, Object> cur) {
        for (ProbeSource s : ProbeRegistry.sources()) {
            try {
                Map<String, Object> d = s.sample();
                if (d == null || d.isEmpty()) continue;
                for (Map.Entry<String, Object> e : d.entrySet()) {
                    cur.put(s.name() + "." + e.getKey(), e.getValue());
                }
                failed.remove(s.name());
            } catch (Throwable broken) {
                if (failed.add(s.name())) {
                    log.warn("源 " + s.name() + " 采样失败(同类只报一次): " + broken.getClass().getName()
                            + ": " + ProbeLog.brief(broken.getMessage()));
                }
            }
        }
        cur.put(ProbeKeys.SOURCES, ProbeRegistry.size());
    }

    /** 越水位 / 首拍 / 变化够大 / 太久没打 —— 才占一行。 */
    private boolean shouldPrint(Map<String, Object> cur, Map<String, Object> last) {
        if (last == null || ticks <= 1) return true;
        if (sincePrint >= ProbeDefaults.DEF_QUIET_TICKS) return true;
        double a = Vitals.asDouble(cur.get(ProbeKeys.HEAP_RATIO), -1), b = Vitals.asDouble(last.get(ProbeKeys.HEAP_RATIO), -1);
        if (a >= 0 && b >= 0 && Math.abs(a - b) >= ProbeDefaults.DEF_QUIET_HEAP_DELTA) return true;
        if (Math.abs(Vitals.asLong(cur.get(ProbeKeys.THREADS)) - Vitals.asLong(last.get(ProbeKeys.THREADS))) >= 8) return true;
        if (Math.abs(Vitals.asLong(cur.get(ProbeKeys.FD_COUNT)) - Vitals.asLong(last.get(ProbeKeys.FD_COUNT))) >= 32) return true;
        long da = Vitals.asLong(cur.get(ProbeKeys.DIRECT_USED)), db = Vitals.asLong(last.get(ProbeKeys.DIRECT_USED));
        return db > 0 && Math.abs(da - db) * 4 >= db;   // 堆外变化 ≥25%
    }

    /** 已完成的拍数（退出遗言里要报「我到底看过几次」）。 */
    long ticks() {
        return ticks;
    }

    /** 累计告警条数。 */
    long alarms() {
        return alarm.totalFired();
    }

    /** 一行读数：分子分母同框，可直接 grep 出趋势（{@code up=} {@code heap=} {@code fd=}）。 */
    static String line(Map<String, Object> c) {
        StringBuilder sb = new StringBuilder(200);
        sb.append("up=").append(Vitals.asLong(c.get(ProbeKeys.UPTIME_SEC))).append('s')
                .append(" heap=").append(Alarm.mb(Vitals.asLong(c.get(ProbeKeys.HEAP_USED))))
                .append('/').append(Alarm.mb(Vitals.asLong(c.get(ProbeKeys.HEAP_COMMITTED))))
                .append('/').append(Alarm.mb(Vitals.asLong(c.get(ProbeKeys.HEAP_MAX))));
        double h = Vitals.asDouble(c.get(ProbeKeys.HEAP_RATIO), -1);
        if (h >= 0) sb.append('(').append(Alarm.pct(h)).append(')');
        sb.append(" meta=").append(Alarm.mb(Vitals.asLong(c.get(ProbeKeys.META_USED))))
                .append(" code=").append(Alarm.mb(Vitals.asLong(c.get(ProbeKeys.CODE_USED))))
                .append(" direct=").append(Alarm.mb(Vitals.asLong(c.get(ProbeKeys.DIRECT_USED))))
                .append('/').append(Vitals.asLong(c.get(ProbeKeys.DIRECT_BUFFERS))).append("buf")
                .append(" fd=").append(Vitals.asLong(c.get(ProbeKeys.FD_COUNT)));
        long fdMax = Vitals.asLong(c.get(ProbeKeys.FD_MAX));
        if (fdMax > 0) sb.append('/').append(fdMax);
        sb.append(" th=").append(Vitals.asLong(c.get(ProbeKeys.THREADS)))
                .append(" gc=").append(Vitals.asLong(c.get(ProbeKeys.GC_YOUNG)))
                .append('+').append(Vitals.asLong(c.get(ProbeKeys.GC_FULL)))
                .append(' ').append(Vitals.asLong(c.get(ProbeKeys.GC_YOUNG_MS))
                        + Vitals.asLong(c.get(ProbeKeys.GC_FULL_MS))).append("ms");
        double cpu = Vitals.asDouble(c.get(ProbeKeys.CPU_PROCESS), -1);
        if (cpu >= 0) sb.append(" cpu=").append(Alarm.pct(cpu));
        double load = Vitals.asDouble(c.get(ProbeKeys.LOAD_AVERAGE), -1);
        if (load >= 0) sb.append(" load=").append(load);
        long n = Vitals.asLong(c.get(ProbeKeys.SOURCES));
        if (n > 0) sb.append(" src=").append(n);
        return sb.toString();
    }
}
