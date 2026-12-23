package dev.harnessj.engine;

import dev.harnessj.event.EventBus;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.ModelLimit;
import dev.harnessj.store.InMemorySessionStore;
import dev.harnessj.store.SessionStore;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link WindowGauge#measureNow} 的<b>三态契约</b>（拍板① 定稿，拆分评估 §P1）。
 *
 * <p>这个方法当前只被 CompactionCoordinator（拆分第 6 步）预置，还没有生产调用点 ——
 * 正因如此更要先用测试锁死语义，否则接入时最容易被改坏。三条断言各钉一件事：
 * <ul>
 *   <li><b>无锚点 ≠ 判不了</b>（2026-12-23 纠偏）：与主循环预检同规则，整段按密度估
 *       （估算值由调用方传入），所以历史短就真能测出 UNDER，不再白白多压一次；</li>
 *   <li><b>UNKNOWN 只剩"窗口未声明"</b>：此时 {@code staleToCompact()==false} ——
 *       宁可多压一次，绝不悄悄丢掉一次合法压缩；</li>
 *   <li><b>OVER / UNDER</b>：UNDER 即前一次压缩的 prune 已让 body 回落 → 跳过重复压缩。
 *       这条正是"三触发点跑三遍 LLM 摘要"那个根因的收口依据。</li>
 * </ul>
 * 复测有效的前提（body 必须是 {@code buildHistory → HistoryView.normalize} 的产物，与发送同源）
 * 属调用方职责，写在 {@link WindowGauge#measureNow} 的 javadoc 里，不在本单测断言范围内。
 */
class WindowGaugeMeasureNowTest {

    private final Path dir = Path.of(System.getProperty("java.io.tmpdir"));

    /** context=200k, output=8k → usable≈192k，threshold=0.6 → 水位≈115.2k。 */
    private WindowGauge gauge() {
        return gauge(new ModelLimit(200_000, 0, 8_000));
    }

    /** 窗口未声明（context/input 均 0）：usableBase=0 → 水位无从算起（known=false）。 */
    private WindowGauge undeclaredGauge() {
        return gauge(new ModelLimit(0, 0, 8_000));
    }

    private WindowGauge gauge(ModelLimit limit) {
        SessionStore store = new InMemorySessionStore();
        store.create("s1", dir.toString(), "mock");
        EngineConfig cfg = new EngineConfig("mock", limit, dir, false, false, 6, 1_000L, false,
                EngineConfig.Compaction.defaults());
        return new WindowGauge(store, new EventBus(), cfg);
    }

    private static Message anchored(Message.Usage usage) {
        return Message.assistant("m1").withFinish(Message.FINISH_STOP, usage);
    }

    @Test
    void 无锚点走整段估算_与预检同规则() {
        // 纠偏断言：无锚点不再是 UNKNOWN。短历史 + 整段估算值很小 → 真能测出 UNDER。
        // 早期实现此处返回 UNKNOWN(=放行)，等于"每次重启后遗留的 pending 压缩无条件白跑一遍
        // LLM 摘要"，且与 loop 的 pre_check 分家 —— 拍板① 第 1 条要求的"口径同源"被违背。
        WindowGauge g = gauge();
        List<Message> body = List.of(Message.user("u1", "hi"));
        WindowGauge.GaugeState s = g.measureNow("s1", body, null, 200L);   // fallback：整段估 ~200 字符
        assertEquals(WindowGauge.GaugeState.UNDER, s, "无锚点必须与预检同规则走估算，而不是判不了");
        assertTrue(s.staleToCompact(), "估算明确没超水位 → 应判 stale，跳过重复压缩");
        // 同样无锚点，但整段估算顶穿水位 → OVER（估算路径也要能触线）
        assertEquals(WindowGauge.GaugeState.OVER, g.measureNow("s1", body, null, 5_000_000L));
    }

    @Test
    void 窗口未声明_UNKNOWN_且保守放行() {
        // UNKNOWN 的唯一触发条件（纠偏后）：limit 未声明窗口 → usableBase=0 → known=false。
        WindowGauge g = undeclaredGauge();
        Message anchor = anchored(new Message.Usage(100, 0, 0, 0, 0));
        WindowGauge.GaugeState s = g.measureNow("s1", List.of(anchor), anchor, 100L);
        assertEquals(WindowGauge.GaugeState.UNKNOWN, s);
        assertFalse(s.staleToCompact(), "UNKNOWN 必须放行压缩（宁可多压，不可丢一次合法压缩）");
    }

    @Test
    void 锚点顶穿水位_OVER() {
        WindowGauge g = gauge();
        // promptTokens=10_000_000 远超任何水位；deltaChars=0（锚点即 body 末尾）
        Message anchor = anchored(new Message.Usage(10_000_000, 0, 0, 0, 0));
        WindowGauge.GaugeState s = g.measureNow("s1", List.of(anchor), anchor, 5_000_000L);
        assertEquals(WindowGauge.GaugeState.OVER, s);
        assertFalse(s.staleToCompact(), "OVER 仍需压缩，不算 stale");
    }

    @Test
    void 水位回落_UNDER_判stale跳过重复压缩() {
        WindowGauge g = gauge();
        // promptTokens 很小 + body 无增量 → guarded << 水位 → UNDER
        Message anchor = anchored(new Message.Usage(100, 0, 0, 0, 0));
        WindowGauge.GaugeState s = g.measureNow("s1", List.of(anchor), anchor, 200L);
        assertEquals(WindowGauge.GaugeState.UNDER, s);
        assertTrue(s.staleToCompact(), "UNDER 即前一次压缩已生效，重复的 pending 压缩应被跳过");
    }
}
