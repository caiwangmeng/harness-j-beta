package dev.harnessj.snapshot;

import dev.harnessj.common.SnapshotDefaults;

/**
 * 快照（影子 git）运行策略。
 *
 * <p>为什么阈值放在本模块而不是 {@code SnapshotDefaults}（harness-common）：概要设计 P10 要求
 * 附属能力整块可摘除，阈值若散落在核心常量类里，摘掉 snapshot 模块时会留下一堆无人引用的常量，
 * 或者反过来——核心被迫为一个可选能力保留配置面。故本模块自用参数一律收在这里。
 *
 * <p>全部字段可用 {@code -Dharness.snapshot.<key>} 覆盖，非法值回落默认而不是抛错——
 * 排障参数不该把快照功能本身关掉（沿用原 keepSteps() 的既有语义与属性名）。
 *
 * <p>相对早期实现的修正：熔断与回收的判据原先散在 {@link ShadowGit} 里写成字面量
 * （一次软失败即永久熔断、{@code prune --expire=now} 零缓冲），导致 12-22 那次
 * 「ref 写失败 → 脏链头 → 整工作区永久失去快照」的事故。现在都成了可观测、可回滚的策略。
 */
public final class SnapshotPolicy {

    /** 系统属性前缀。 */
    public static final String PROP = "harness.snapshot.";

    /** 每会话保留的快照步数，满则断链。属性 {@code keep}，与旧 {@code -Dharness.snapshot.keep} 兼容。 */
    private final int keepSteps;
    /** 连续软失败达到此数才熔断（git 超时不受此限，见 {@link #breakOnTimeoutForever}）。 */
    private final int breakAfterSoftFailures;
    /** 熔断冷却：>0 时到期自动恢复，避免一次偶发把整个工作区永久判死。 */
    private final long breakCooldownMs;
    /** {@code git prune --expire=<此值>}；必须是正缓冲，零缓冲会删掉刚 commit-tree 出的对象。 */
    private final String pruneExpire;
    /** 影子仓体积低于此值时跳过回收——没到需要 gc 的量级就别去和 track 抢仓库。 */
    private final long pruneFloorBytes;
    /** 两次回收的最小间隔。 */
    private final long pruneBackoffMs;
    /** 总开关：true 时本模块彻底惰性（等价 --no-snapshot）。 */
    private final boolean forceOff;

    private SnapshotPolicy(int keepSteps, int breakAfterSoftFailures, long breakCooldownMs,
                           String pruneExpire, long pruneFloorBytes, long pruneBackoffMs, boolean forceOff) {
        this.keepSteps = keepSteps;
        this.breakAfterSoftFailures = breakAfterSoftFailures;
        this.breakCooldownMs = breakCooldownMs;
        this.pruneExpire = pruneExpire;
        this.pruneFloorBytes = pruneFloorBytes;
        this.pruneBackoffMs = pruneBackoffMs;
        this.forceOff = forceOff;
    }

    /** 默认策略（读系统属性）。 */
    public static SnapshotPolicy fromProperties() {
        int keep = positiveInt(PROP + "keep", SnapshotDefaults.DEF_SNAP_KEEP_STEPS);
        int strikes = nonNegativeInt(PROP + "breakAfter", 3);
        long cooldown = nonNegativeLong(PROP + "breakCooldownMin", 30L) * 60_000L;
        String expire = gitDate(PROP + "pruneExpire", "2.days.ago");
        long floor = nonNegativeLong(PROP + "pruneFloorMb", 64L) * 1024L * 1024L;
        long backoff = nonNegativeLong(PROP + "pruneBackoffMin", 60L) * 60_000L;
        boolean off = bool(PROP + "disable", false);
        return new SnapshotPolicy(keep, strikes, cooldown, expire, floor, backoff, off);
    }

    /** 测试/自定义构造：不走系统属性。 */
    public static SnapshotPolicy of(int keepSteps, int breakAfterSoftFailures, long breakCooldownMs,
                                    String pruneExpire, long pruneFloorBytes, long pruneBackoffMs, boolean forceOff) {
        return new SnapshotPolicy(Math.max(1, keepSteps), Math.max(1, breakAfterSoftFailures),
                Math.max(0, breakCooldownMs),
                pruneExpire == null || pruneExpire.isBlank() ? "2.days.ago" : pruneExpire,
                Math.max(0, pruneFloorBytes), Math.max(0, pruneBackoffMs), forceOff);
    }

    /** 把默认值回填成一份可读日志串（装配层 INFO 用）。 */
    public String describe() {
        return "keep=" + keepSteps + ",strikes=" + breakAfterSoftFailures
                + ",cooldownMs=" + breakCooldownMs + ",pruneExpire=" + pruneExpire
                + ",pruneFloorMb=" + (pruneFloorBytes / (1024 * 1024))
                + ",pruneBackoffMin=" + (pruneBackoffMs / 60_000) + ",off=" + forceOff;
    }

    public int keepSteps() {
        return keepSteps;
    }

    public int breakAfterSoftFailures() {
        return breakAfterSoftFailures;
    }

    public long breakCooldownMs() {
        return breakCooldownMs;
    }

    public String pruneExpire() {
        return pruneExpire;
    }

    public long pruneFloorBytes() {
        return pruneFloorBytes;
    }

    public long pruneBackoffMs() {
        return pruneBackoffMs;
    }

    public boolean forceOff() {
        return forceOff;
    }

    // ---- 属性读取：非法值回落默认 ----

    private static int positiveInt(String key, int def) {
        int v = intProp(key, def);
        return v >= 1 ? v : def;
    }

    private static int nonNegativeInt(String key, int def) {
        int v = intProp(key, def);
        return v >= 0 ? v : def;
    }

    private static long nonNegativeLong(String key, long def) {
        long v = longProp(key, def);
        return v >= 0 ? v : def;
    }

    /** 非法值必须回落默认而不是抛异常——否则一条写错的 -D 会让装配整个炸掉。 */
    private static int intProp(String key, int def) {
        String v = System.getProperty(key);
        if (v == null || v.isBlank()) return def;
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException bad) {
            return def;
        }
    }

    private static long longProp(String key, long def) {
        String v = System.getProperty(key);
        if (v == null || v.isBlank()) return def;
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException bad) {
            return def;
        }
    }

    private static boolean bool(String key, boolean def) {
        String v = System.getProperty(key);
        if (v == null || v.isBlank()) return def;
        String t = v.trim();
        if (t.equals("1") || t.equalsIgnoreCase("true") || t.equalsIgnoreCase("yes")) return true;
        if (t.equals("0") || t.equalsIgnoreCase("false") || t.equalsIgnoreCase("no")) return false;
        return def;
    }

    /**
     * git approxidate 串（如 {@code 2.days.ago}）。挡掉能拼进命令行的危险字符——
     * 这个值最终作为 {@code --expire=} 参数尾巴进 git，不接受空格与短横线开头。
     */
    private static String gitDate(String key, String def) {
        String v = System.getProperty(key);
        if (v == null || v.isBlank()) return def;
        String t = v.trim();
        if (t.startsWith("-") || t.contains(" ") || t.contains(";") || t.contains("|")) return def;
        return t;
    }
}
