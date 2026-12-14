package dev.harnessj.probe.agent;

import dev.harnessj.probe.ProbeDefaults;
import dev.harnessj.probe.ProbeKeys;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 越水位判定（探针唯一带「意见」的部分，其余都只是读数）。
 *
 * <p>三条纪律：
 * <ul>
 *   <li><b>分子分母同框</b>（CR-1.4）：每条告警都写成 {@code used/max(ratio) 阈值=}，不许只说「偏高」；</li>
 *   <li><b>同源一次性化</b>（CR-7）：同一 kind 在冷却窗内只报一次，条件解除后重新武装——
 *       既不能刷屏，也不能因为报过一次就再也不报；</li>
 *   <li><b>只在有名字的东西上判</b>：拿不到的值（比例返回 -1）直接跳过，不拿 0 当「没问题」。</li>
 * </ul>
 */
final class Alarm {

    /** 一条越水位：{@code severe=true} 走 ERROR，其余 WARN。 */
    record Item(String kind, String msg, boolean severe) {
    }

    /** 同一 kind 的冷却窗（秒）。持续恶化时每 10 拍还能再看见一次。 */
    private static final long COOLDOWN_SEC = 600;

    private final Map<String, Long> firedAt = new HashMap<>();
    private final long directCapBytes;
    private long firedTotal;

    Alarm() {
        this.directCapBytes = parseMemFlag(
                ManagementFactory.getRuntimeMXBean().getInputArguments(), "-XX:MaxDirectMemorySize=");
    }

    List<Item> evaluate(Map<String, Object> cur, Map<String, Object> prev, long deltaMs) {
        List<Item> out = new ArrayList<>();
        double heap = Vitals.asDouble(cur.get(ProbeKeys.HEAP_RATIO), -1);
        long used = Vitals.asLong(cur.get(ProbeKeys.HEAP_USED));
        long committed = Vitals.asLong(cur.get(ProbeKeys.HEAP_COMMITTED));
        long max = Vitals.asLong(cur.get(ProbeKeys.HEAP_MAX));
        long upSec = Vitals.asLong(cur.get(ProbeKeys.UPTIME_SEC));

        if (heap >= 0) {
            if (heap >= ProbeDefaults.DEF_HEAP_CRIT_RATIO) {
                fire(out, "heap-crit", "heap=" + mb(used) + "/" + mb(max) + "(" + pct(heap) + ") 已越过 "
                        + pct(ProbeDefaults.DEF_HEAP_CRIT_RATIO) + "，下一次大请求体可能就是 OOM（本机 Xmx 定档见 bin/jvm-opts.sh）", true);
            } else if (heap >= ProbeDefaults.DEF_HEAP_WARN_RATIO) {
                fire(out, "heap-warn", "heap=" + mb(used) + "/" + mb(max) + "(" + pct(heap) + ") 越过 "
                        + pct(ProbeDefaults.DEF_HEAP_WARN_RATIO), false);
            } else {
                clear("heap-warn");
                clear("heap-crit");
            }
        }
        // committed 长期数倍于 used 说明 G1PeriodicGC/SoftMax 的「把内存还给系统」没生效。
        if (used > 0 && committed / used >= ProbeDefaults.DEF_COMMIT_IDLE_WARN_RATIO
                && heap >= 0 && heap < ProbeDefaults.DEF_HEAP_WARN_RATIO && upSec > 600) {
            fire(out, "heap-uncommit", "committed=" + mb(committed) + " 是 used=" + mb(used)
                    + " 的 " + (committed / used) + " 倍且已运行 " + (upSec / 60) + " 分钟：周期 GC 未 uncommit，内存没还给系统", false);
        } else {
            clear("heap-uncommit");
        }

        checkRatio(out, "meta", Vitals.asDouble(cur.get(ProbeKeys.META_RATIO), -1),
                Vitals.asLong(cur.get(ProbeKeys.META_USED)), "Metaspace", ProbeDefaults.DEF_META_WARN_RATIO);
        checkRatio(out, "code", Vitals.asDouble(cur.get(ProbeKeys.CODE_RATIO), -1),
                Vitals.asLong(cur.get(ProbeKeys.CODE_USED)), "CodeCache", ProbeDefaults.DEF_CODE_WARN_RATIO);

        if (directCapBytes > 0) {
            long d = Vitals.asLong(cur.get(ProbeKeys.DIRECT_USED));
            double r = Vitals.ratio(d, directCapBytes);
            checkRatio(out, "direct", r, d, "direct(堆外)", ProbeDefaults.DEF_DIRECT_WARN_RATIO);
        }
        long fdMax = Vitals.asLong(cur.get(ProbeKeys.FD_MAX));
        if (fdMax > 0) {
            long fd = Vitals.asLong(cur.get(ProbeKeys.FD_COUNT));
            checkRatio(out, "fd", Vitals.ratio(fd, fdMax), fd, "fd=" + fd + "/" + fdMax,
                    ProbeDefaults.DEF_FD_WARN_RATIO);
        } else {
            long fd = Vitals.asLong(cur.get(ProbeKeys.FD_COUNT));
            long last = prev == null ? 0L : Vitals.asLong(prev.get(ProbeKeys.FD_COUNT));
            if (last > 0 && fd - last >= 300) {
                fire(out, "fd-grow", "fd " + last + " → " + fd + "（一拍涨 " + (fd - last) + "）：连接/文件流没关", false);
            } else {
                clear("fd-grow");
            }
        }

        if (prev != null && deltaMs > 5_000) {
            long gcMs = (Vitals.asLong(cur.get(ProbeKeys.GC_YOUNG_MS)) + Vitals.asLong(cur.get(ProbeKeys.GC_FULL_MS)))
                    - (Vitals.asLong(prev.get(ProbeKeys.GC_YOUNG_MS)) + Vitals.asLong(prev.get(ProbeKeys.GC_FULL_MS)));
            double cost = (double) gcMs / (double) deltaMs;
            if (cost >= ProbeDefaults.DEF_GC_COST_WARN_RATIO) {
                fire(out, "gc-cost", "这 " + (deltaMs / 1000) + "s 内 GC 停顿 " + gcMs + "ms，占墙钟 "
                        + pct(cost) + "（阈值 " + pct(ProbeDefaults.DEF_GC_COST_WARN_RATIO) + "）：2 核机器已在忙着回收而不是干活", true);
            } else {
                clear("gc-cost");
            }
            long th = Vitals.asLong(cur.get(ProbeKeys.THREADS)) - Vitals.asLong(prev.get(ProbeKeys.THREADS));
            if (th >= 50) {
                fire(out, "thread-surge", "线程数 " + Vitals.asLong(prev.get(ProbeKeys.THREADS)) + " → "
                        + Vitals.asLong(cur.get(ProbeKeys.THREADS)) + "（+" + th + "）：并发批次未收敛？", false);
            } else {
                clear("thread-surge");
            }
        }

        deadlock(out);
        return out;
    }

    /** 死锁是 synchronize + 锁内 IO 的必然怀疑项（本机 sqlite 全方法 synchronized），值得主动查。 */
    private void deadlock(List<Item> out) {
        try {
            ThreadMXBean t = ManagementFactory.getThreadMXBean();
            long[] ids = t.findDeadlockedThreads();
            if (ids == null || ids.length == 0) {
                clear("deadlock");
                return;
            }
            StringBuilder sb = new StringBuilder("检测到 " + ids.length + " 个线程参与死锁：");
            for (int i = 0; i < Math.min(5, ids.length); i++) {
                var info = t.getThreadInfo(ids[i]);
                if (info == null) continue;
                sb.append(info.getThreadName()).append('(').append(info.getThreadState()).append(") ");
            }
            fire(out, "deadlock", sb.toString(), true);
        } catch (Throwable unsupported) {
            // 某些 JVM 实现不支撑死锁检测：没有信号不等于没有死锁，这里不编造结论
        }
    }

    private void checkRatio(List<Item> out, String kind, double ratio, long used, String label, double threshold) {
        if (ratio < 0) return;
        if (ratio >= threshold) {
            fire(out, kind, label + "=" + mb(used) + " 达上限的 " + pct(ratio) + "（阈值 " + pct(threshold) + "）", false);
        } else {
            clear(kind);
        }
    }

    private void fire(List<Item> out, String kind, String msg, boolean severe) {
        long now = System.currentTimeMillis() / 1000L;
        Long last = firedAt.get(kind);
        if (last != null && now - last < COOLDOWN_SEC) return;
        firedAt.put(kind, now);
        firedTotal++;
        out.add(new Item(kind, msg, severe));
    }

    /** 累计真正吐出的告警条数（进快照，用来判断「这段时间到底出过几次事」）。 */
    long totalFired() {
        return firedTotal;
    }

    private void clear(String kind) {
        firedAt.remove(kind);
    }

    /** 解析 {@code -XX:MaxDirectMemorySize=128m} 这类带单位参数；解析不出返回 0（调用方据此跳过判定）。 */
    private static long parseMemFlag(List<String> args, String prefix) {
        long best = 0;
        for (String a : args) {
            if (!a.startsWith(prefix)) continue;
            String v = a.substring(prefix.length()).trim().toLowerCase();
            long mult = 1;
            if (v.endsWith("g")) {
                mult = 1024L * 1024 * 1024;
                v = v.substring(0, v.length() - 1);
            } else if (v.endsWith("m")) {
                mult = 1024 * 1024;
                v = v.substring(0, v.length() - 1);
            } else if (v.endsWith("k")) {
                mult = 1024L;
                v = v.substring(0, v.length() - 1);
            }
            try {
                long n = Long.parseLong(v);
                if (n > 0) best = n * mult;
            } catch (NumberFormatException badValue) {
                // 0 表示「等同于 Xmx」，此时按上限判定没有意义，跳过
            }
        }
        return best;
    }

    static String mb(long bytes) {
        if (bytes < 0) return "?";
        if (bytes < 1024) return bytes + "b";
        double m = bytes / (1024d * 1024d);
        return (m >= 10 ? Math.round(m) : Math.round(m * 10) / 10d) + "m";
    }

    static String pct(double ratio) {
        return Math.round(ratio * 100) + "%";
    }
}
