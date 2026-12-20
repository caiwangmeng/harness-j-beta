package dev.harnessj.cli.im;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 长连接活性看门狗的分级判定。
 *
 * <p>这个类值得单独测，是因为<b>两个方向的错都有代价</b>：
 * <ul>
 *   <li>漏报＝继续被"飞书点了没反应、日志一行不报"困住（本次排障绕了十几轮的直接原因）；</li>
 *   <li>误报＝夜间盘/周末挂机天天弹 WARN，看门狗沦为噪音，真出事时没人再看它。</li>
 * </ul>
 * 所以重点不是"能不能算出静默时长"，而是<b>闲置与假死必须分开</b>——
 * 靠的就是同时看"零入站"与"SDK 心跳是否还在跑"这两个正交信号。
 */
class ImLivenessTest {

    private static final int STALE = 900;          // 阈值 15 分钟
    private static final long NOW = 1_800_000_000_000L;

    /** 造一份活性快照；键名与 FeishuChannel.liveness() 对齐，写错键名测试会立刻失败。 */
    private static Map<String, String> live(long lastInboundMs, String heartbeat,
                                            String connected, String ever) {
        return Map.of(
                "lastInboundMs", String.valueOf(lastInboundMs),
                "sinceStartMs", String.valueOf(Math.max(0, NOW - lastInboundMs)),
                "lastInboundKind", lastInboundMs > 0 ? "message" : "",
                "inboundCount", lastInboundMs > 0 ? "7" : "0",
                "connected", connected,
                "heartbeat", heartbeat,
                "everConnected", ever,
                "reconnecting", "false",
                "reconnectCount", "0");
    }

    // ---------- 不该报警的三种情形 ----------

    /** 刚收到过事件：完全正常。 */
    @Test
    void okRightAfterInbound() {
        ImLiveness w = new ImLiveness(STALE);
        ImLiveness.Verdict v = w.judge(live(NOW - 5_000, "true", "true", "true"), NOW);
        assertEquals(ImLiveness.Level.OK, v.level());
        assertFalse(v.alarm());
    }

    /**
     * <b>久无入站但心跳仍在跑＝只是没人用</b>。这条是防误报的核心：
     * 只看"零入站"会把夜间盘天天报一遍。
     */
    @Test
    void idleWhenHeartbeatAliveIsNotAnAlarm() {
        ImLiveness w = new ImLiveness(STALE);
        ImLiveness.Verdict v = w.judge(live(NOW - 10L * 3600_000, "true", "true", "true"), NOW);
        assertEquals(ImLiveness.Level.IDLE, v.level());
        assertFalse(v.alarm(), "闲置不该报警，否则看门狗会变成噪音：" + v.detail());
    }

    /** 从没连上过（握手未完成）：归为"读不到/未知"，不是假死——进程刚起就报 DEAD 属于冤枉。 */
    @Test
    void neverConnectedIsNotDead() {
        ImLiveness w = new ImLiveness(STALE);
        ImLiveness.Verdict v = w.judge(live(0, "false", "true", "false"), NOW);
        assertEquals(ImLiveness.Level.UNKNOWN, v.level());
        assertFalse(v.alarm());
    }

    // ---------- 该报警的三种假死形态 ----------

    /**
     * <b>本次故障的真实形态</b>：isConnected=true、心跳停了、久无入站 —— 典型假活。
     *
     * <p>这是整套判定存在的理由：现象上它与"没人用机器人"在日志里长得一模一样
     * （都是零条记录），只有读到 SDK 心跳循环状态才能把它们分开。
     */
    @Test
    void detectsFakeAliveConnection() {
        ImLiveness w = new ImLiveness(STALE);
        ImLiveness.Verdict v = w.judge(live(NOW - 40L * 60_000, "false", "true", "true"), NOW);
        assertEquals(ImLiveness.Level.DEAD, v.level());
        assertTrue(v.alarm());
        assertTrue(v.detail().contains("心跳"), "告警要说出判据，便于确认不是误报：" + v.detail());
    }

    /** SDK 自己承认断开：不必再看心跳，直接确诊。 */
    @Test
    void disconnectedIsDeadEvenIfHeartbeatUnknown() {
        ImLiveness w = new ImLiveness(STALE);
        ImLiveness.Verdict v = w.judge(live(NOW - 3600_000, "unknown", "false", "true"), NOW);
        assertEquals(ImLiveness.Level.DEAD, v.level());
        assertTrue(v.alarm());
    }

    /** 读不到心跳（SDK 换版本改了字段名）+ 久无入站：可疑，宁可报也不能装死。 */
    @Test
    void unknownHeartbeatWithLongSilenceIsSuspect() {
        ImLiveness w = new ImLiveness(STALE);
        ImLiveness.Verdict v = w.judge(live(NOW - 2L * 3600_000, "unknown", "true", "true"), NOW);
        assertEquals(ImLiveness.Level.SUSPECT, v.level());
        assertTrue(v.alarm());
    }

    /** 一次入站都没有、但进程已起了很久：静默要量到启动时刻，不能算成 0。 */
    @Test
    void silenceMeasuredFromStartWhenNoInboundEver() {
        ImLiveness w = new ImLiveness(STALE);
        Map<String, String> m = Map.of(
                "lastInboundMs", "0", "sinceStartMs", String.valueOf(2L * 3600_000),
                "connected", "true", "heartbeat", "false", "everConnected", "true",
                "inboundCount", "0", "lastInboundKind", "");
        ImLiveness.Verdict v = w.judge(m, NOW);
        assertEquals(ImLiveness.Level.DEAD, v.level());
        assertEquals(2L * 3600_000, v.silenceMs());
    }

    // ---------- 节流与开关 ----------

    /** 告警要节流：一次故障每轮都判 DEAD，不节流就会把日志刷满、把真信息埋掉。 */
    @Test
    void warnIsThrottled() {
        ImLiveness w = new ImLiveness(STALE);
        ImLiveness.Verdict v = w.judge(live(NOW - 3600_000, "false", "true", "true"), NOW);
        assertTrue(w.shouldWarn(v, NOW), "首次告警必须放行");
        assertFalse(w.shouldWarn(v, NOW + 10_000), "紧接着的重复告警要压住");
        assertTrue(w.shouldWarn(v, NOW + STALE * 1000L + 1_000), "过了窗口要再提醒一次");
    }

    /** 阈值 0＝关闭：不判定、不告警（有人就是不想被提醒）。 */
    @Test
    void zeroThresholdDisablesWatchdog() {
        ImLiveness w = new ImLiveness(0);
        assertTrue(w.disabled());
        ImLiveness.Verdict v = w.judge(live(NOW - 10L * 3600_000, "false", "true", "true"), NOW);
        assertEquals(ImLiveness.Level.UNKNOWN, v.level());
        assertFalse(w.shouldWarn(v, NOW));
    }

    /** 非飞书通道不提供 liveness（契约里是 default 空表）：必须安静，不能报"连接死了"。 */
    @Test
    void emptyLivenessIsUnknownNotDead() {
        ImLiveness w = new ImLiveness(STALE);
        assertEquals(ImLiveness.Level.UNKNOWN, w.judge(Map.of(), NOW).level());
        assertEquals(ImLiveness.Level.UNKNOWN, w.judge(null, NOW).level());
    }

    /** 脏数据不能把看门狗弄崩（键缺失/非数字都应落到可解释的档位）。 */
    @Test
    void malformedSnapshotDoesNotThrow() {
        ImLiveness w = new ImLiveness(STALE);
        ImLiveness.Verdict v = w.judge(Map.of("connected", "true", "heartbeat", "TRUE"), NOW);
        assertEquals(ImLiveness.Level.UNKNOWN, v.level());   // 心跳值大小写不匹配→按 unknown 处理
    }

    /** 时长给人看，毫秒数没用；单位分档要正确。 */
    @Test
    void formatsHumanReadableDuration() {
        assertEquals("0 秒", ImLiveness.ago(0));
        assertEquals("45 秒", ImLiveness.ago(45_000));
        assertEquals("8 分", ImLiveness.ago(8 * 60_000));
        assertEquals("3 小时 12 分", ImLiveness.ago((3 * 60 + 12) * 60_000L));
        assertEquals("2 天", ImLiveness.ago(48L * 3600_000));
    }
}
