package dev.harnessj.context;

import dev.harnessj.schema.Message;
import dev.harnessj.schema.ModelLimit;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 上下文窗口快照口径：锚点+增量、判定值含余量、未声明窗口不外泄水位线，且与 {@link Overflow} 同判据。
 * 页面直接展示这些数，所以口径必须由测试钉住（前端不再复算）。
 */
class ContextMeterTest {

    /** 密度 0.5 tk/char（先验等效 10000/20000 会被 clamp 到 [0.2,1.2] 内，无需采样即可得确定值）。 */
    private static TokenRatioEstimator est() {
        return new TokenRatioEstimator(5_000, 10_000);
    }

    @Test
    void 有锚点时增量按密度补_判定值多算安全余量() {
        Message.Usage anchor = new Message.Usage(8_000, 10, 3, 500, 200);   // promptTokens = 8700
        ContextMeter.Snapshot s = ContextMeter.measure(anchor, 1_000, est(),
                new ModelLimit(200_000, 0, 8_000), 0, 0.0, 12);

        assertEquals(8_700, s.anchorTokens(), "锚点只取 prompt 三桶，实际=" + s.anchorTokens());
        assertEquals(500, s.delta(), "1000 字符 × 0.5 = 500，实际=" + s.delta());
        assertEquals(9_200, s.used(), "显示值 = 锚点 + 无余量增量");
        // 判定值只放大增量：8700 + ceil(1000×0.5×1.15) = 8700 + 575
        assertEquals(9_275, s.guarded(), "实际=" + s.guarded());
        assertFalse(s.estimated(), "已有实测锚点，不该整段标估算");
        assertEquals(4.6, s.percent(), 0.001, "9200/200000 = 4.6%");
    }

    @Test
    void 无锚点时整段估并标记estimated() {
        ContextMeter.Snapshot s = ContextMeter.measure(null, 20_000, est(),
                new ModelLimit(100_000, 0, 4_000), 0, 0.0, 3);
        assertEquals(0, s.anchorTokens());
        assertEquals(10_000, s.used(), "无实测基线 → 整段按密度换算");
        assertTrue(s.estimated(), "页面要据此打「~」");
        // 整段估算余量收紧到 1.25（CTX-01）：ceil(20000×0.5×1.25)=12500，比 1.15 更早触线。
        assertEquals(12_500, s.guarded(), "估算基线判定值应收紧余量，实际=" + s.guarded());
    }

    @Test
    void 声明input时水位与显示分母同源_CTX05() {
        ModelLimit l = new ModelLimit(200_000, 100_000, 8_000);
        ContextMeter.Snapshot s = ContextMeter.measure(new Message.Usage(50_000, 10, 0, 0, 0), 0, est(),
                l, 20_000, 0.6, 5);
        assertEquals(100_000, s.limit(), "显示分母=inputWindow=min(input,context)");
        assertEquals(60_000, s.watermark(), "水位=min(input,context)×0.6，不扣 reserved");
        assertEquals(Overflow.usableTokens(l, l.maxOutputTokens(), 20_000, 0.6), s.watermark(),
                "判定水位与显示必须同源");
    }

    @Test
    void 未声明窗口不报百分比也不外泄水位线() {
        ContextMeter.Snapshot s = ContextMeter.measure(new Message.Usage(9_000, 10, 0, 0, 0), 0, est(),
                new ModelLimit(0, 0, 0), 0, 0.0, 5);
        assertFalse(s.known(), "limit.context<=0 即未知");
        assertEquals(0, s.watermark(), "不得把 Long.MAX_VALUE 当水位线外发");
        assertEquals(-1, s.percent(), "未知窗口返回 -1（页面显示「—」而不是 0%）");
        assertEquals(-1, s.headroom());
        assertFalse(s.overWatermark(), "未知窗口永不判定触线");
        assertEquals(9_000, s.used(), "绝对值仍然要给，用户看得到体量");
    }

    @Test
    void 输入上限比窗口小时取小() {
        // 有些目录把 input 报得比 context 还大，或反过来：真正能吃的输入是两者取小。[OC compaction.ts:1251]
        assertEquals(128_000, ContextMeter.inputWindow(new ModelLimit(200_000, 128_000, 8_000)));
        assertEquals(200_000, ContextMeter.inputWindow(new ModelLimit(200_000, 0, 8_000)), "未声明 input 用 context");
        assertEquals(0, ContextMeter.inputWindow(null));
    }

    @Test
    void 触线判定与Overflow同判据() {
        ModelLimit limit = new ModelLimit(12_000, 0, 2_000);
        Message.Usage anchor = new Message.Usage(8_500, 10, 0, 0, 0);
        ContextMeter.Snapshot s = ContextMeter.measure(anchor, 3_000, est(), limit, 0, 0.6, 7);

        // base = 12000 - min(40000, 2000) = 10000；threshold 口径基数统一用 base → 10000×0.6 = 6000
        assertEquals(6_000, s.watermark(), "水位线必须与 Overflow.usableTokens 同值");
        assertEquals(Overflow.usableTokens(limit, limit.maxOutputTokens(), 0, 0.6), s.watermark());
        // 判定值 8500 + ceil(3000×0.5×1.15) = 8500 + 1725 = 10225 ≥ 6000 → 已触线
        assertTrue(s.overWatermark(), "guarded=" + s.guarded() + " watermark=" + s.watermark());
        assertTrue(s.headroom() < 0, "触线时余量为负，页面据此提示");
        assertTrue(Overflow.isOverflow(anchor, limit, limit.maxOutputTokens(), 0,
                        s.guarded() - s.anchorTokens(), 0.6),
                "快照口径与溢出判定必须给出同一个结论");
    }

    @Test
    void 超窗口百分比不夹到100() {
        // 夹成 100% 会把"刚好用完"和"已超 40k"混为一谈——超线必须看得出来。
        ContextMeter.Snapshot s = ContextMeter.measure(new Message.Usage(280_000, 0, 0, 0, 0), 0, est(),
                new ModelLimit(200_000, 0, 8_000), 0, 0.0, 20);
        assertEquals(140, s.percent(), 0.001, "实际=" + s.percent());
    }
}
