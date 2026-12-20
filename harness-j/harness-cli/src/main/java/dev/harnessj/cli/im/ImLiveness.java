package dev.harnessj.cli.im;

import java.util.Map;

/**
 * IM 长连接活性判定（看门狗）。
 *
 * <p><b>它解决的问题</b>：飞书长连接会<b>假活</b>——TCP 仍 Established、{@code isConnected()}
 * 恒 true，但平台侧早把这条 device_id 摘了，于是事件一条不进、日志一行不报。本次排障就卡在这：
 * 「菜单点了没反应」与「根本没人用机器人」在日志里长得<b>一模一样</b>。
 *
 * <p><b>判据为什么要两个信号</b>（单看任何一个都会误报或永不发现）：
 * <ul>
 *   <li>只看<b>零入站</b>：夜间盘没人发消息也是零入站 → 天天误报；</li>
 *   <li>只看 <b>{@code isConnected()}</b>：假死时它仍是 true → 永远发现不了；</li>
 *   <li>加读 SDK 的 {@code pingLoopRunning}（心跳循环）：心跳还在跑＝链路活着，
 *       零入站只是没人用（IDLE，<b>不报警</b>）；心跳停了且零入站＝假死（DEAD，报警）。</li>
 * </ul>
 *
 * <p><b>刻意不自动重连</b>：serve 上可能正跑着长任务，重启通道会打断进行中的 run 与卡片流。
 * 本类只负责把事实说出来（日志 WARN + 管理台一行），重连交给人——与 {@code ImMount}
 * 不做热加载是同一个取向。
 *
 * <p>无后台线程：由 {@code ImMount} 已有的待办轮询线程按周期调 {@link #judge}。
 */
final class ImLiveness {

    /** 判定档位。顺序即严重程度，{@code >=STALE} 才值得打扰人。 */
    enum Level {
        /** 刚收到过事件，一切正常。 */
        OK,
        /** 久无入站，但心跳在跑——只是没人用，正常状态。 */
        IDLE,
        /** 读不到活性数据（非飞书通道 / SDK 换版本导致字段名变化）。 */
        UNKNOWN,
        /** 心跳状态读不到，但久无入站：可疑，不能确诊。 */
        SUSPECT,
        /** 心跳已停且久无入站：连接假死，事件不会再来。 */
        DEAD
    }

    /** 一次判定：档位 + 静默时长 + 给人看的一行说明（含判据本身，便于复核不是误报）。 */
    record Verdict(Level level, long silenceMs, String detail) {
        boolean alarm() { return level == Level.DEAD || level == Level.SUSPECT; }

        /** 静默时长的人话形态（手机上读毫秒没意义）。 */
        String silence() {
            return ago(silenceMs);
        }
    }

    /**
     * 时长 → 人话（{@code 12 秒 / 8 分 / 3 小时 12 分 / 2 天}）。
     *
     * <p>管理台要单独显示"最后一次入站是多久前"，那时只有毫秒数、没有 Verdict，
     * 所以抽成静态方法给两处共用，而不是在 ImBridge 里再写一份格式化。
     */
    static String ago(long ms) {
        if (ms <= 0) return "0 秒";
        long s = ms / 1000;
        if (s < 60) return s + " 秒";
        long m = s / 60;
        if (m < 60) return m + " 分";
        long h = m / 60;
        return h < 24 ? (h + " 小时 " + (m % 60) + " 分") : (h / 24 + " 天");
    }

    private final int staleSeconds;
    /** 两次告警的最小间隔（毫秒），防刷屏——一次故障每轮都判 DEAD 会淹掉日志。 */
    private final long warnGapMs;
    private volatile long lastWarnAt;

    ImLiveness(int staleSeconds) {
        this.staleSeconds = Math.max(0, staleSeconds);
        // 告警间隔取阈值本身（且不低于 5 分钟）：阈值设 15 分钟就是每 15 分钟最多提醒一次。
        this.warnGapMs = Math.max(300_000L, this.staleSeconds * 1000L);
    }

    /** 关闭态：阈值<=0 时永不出告警，{@link #judge} 直接给 UNKNOWN。 */
    boolean disabled() {
        return staleSeconds <= 0;
    }

    int staleSeconds() {
        return staleSeconds;
    }

    /**
     * 据活性快照判定。
     *
     * @param live {@code ImChannel.liveness()} 的返回；空表=通道不提供
     * @param now  当前毫秒（外部传入以便单测断言）
     */
    Verdict judge(Map<String, String> live, long now) {
        if (disabled()) return new Verdict(Level.UNKNOWN, 0, "看门狗已关闭（watchdog_stale_seconds<=0）");
        if (live == null || live.isEmpty()) return new Verdict(Level.UNKNOWN, 0, "通道未提供活性数据");

        long last = num(live.get("lastInboundMs"));
        long since = num(live.get("sinceStartMs"));
        // 静默时长：有过事件就量到上次事件；一次都没有就量到本次启动（否则刚起进程误判久无入站）。
        long silenceMs = last > 0 ? Math.max(0, now - last) : Math.max(0, since);
        boolean stale = silenceMs >= staleSeconds * 1000L;

        String hb = live.getOrDefault("heartbeat", "unknown");
        boolean connected = "true".equals(live.getOrDefault("connected", "false"));
        String counts = "入站 " + live.getOrDefault("inboundCount", "0") + " 条"
                + (live.getOrDefault("lastInboundKind", "").isEmpty() ? ""
                        : "，最近一类 " + live.get("lastInboundKind"));

        // SDK 自己承认断了：这是最硬的信号，不必再看心跳。
        if (!connected) {
            return new Verdict(Level.DEAD, silenceMs,
                    "长连接已断开（isConnected=false）；" + counts + "，静默 " + fmt(silenceMs));
        }
        if ("true".equals(hb)) {
            // 心跳在跑＝隧道活着，此时零入站只是没人用。这条分支正是"不误报"的关键。
            return new Verdict(stale ? Level.IDLE : Level.OK, silenceMs,
                    "心跳正常；" + counts + "，静默 " + fmt(silenceMs)
                            + (stale ? "（久无入站，属正常闲置）" : ""));
        }
        if ("false".equals(hb)) {
            // 从没连上过（握手失败/刚起）与连过又掉，是两件事：只有后者算假死。
            boolean ever = !"false".equals(live.getOrDefault("everConnected", "true"));
            if (!ever) {
                return new Verdict(Level.UNKNOWN, silenceMs,
                        "长连接尚未建立成功过（握手未完成）；本次启动 " + fmt(silenceMs));
            }
            return new Verdict(stale ? Level.DEAD : Level.SUSPECT, silenceMs,
                    "心跳循环已停但 isConnected=true —— 典型假活：TCP 还在、平台侧已摘掉本连接；"
                            + counts + "，静默 " + fmt(silenceMs));
        }
        // 心跳读不到（SDK 换版本改了字段名）：降级但别装死，久无入站仍给 SUSPECT。
        return new Verdict(stale ? Level.SUSPECT : Level.UNKNOWN, silenceMs,
                "读不到 SDK 心跳状态（字段可能随版本变动）；" + counts + "，静默 " + fmt(silenceMs));
    }

    /** 是否该打 WARN（带节流）。只在需要打扰人时消耗节流窗口。 */
    boolean shouldWarn(Verdict v, long now) {
        if (!v.alarm() || warnGapMs <= 0) return false;
        long prev = lastWarnAt;
        if (now - prev < warnGapMs) return false;
        lastWarnAt = now;      // 粗粒度即可：并发重复打一行不构成问题
        return true;
    }

    /** 测试用：把节流窗口抹掉，让每次判定都能告警。 */
    void resetWarnWindow(long now) {
        lastWarnAt = now - warnGapMs - 1;
    }

    private static String fmt(long ms) {
        return ms <= 0 ? "无" : (ms < 60_000 ? (ms / 1000 + " 秒") : (ms / 60000 + " 分"));
    }

    private static long num(String s) {
        try {
            return s == null ? 0L : Long.parseLong(s.trim());
        } catch (NumberFormatException bad) {
            return 0L;
        }
    }
}

