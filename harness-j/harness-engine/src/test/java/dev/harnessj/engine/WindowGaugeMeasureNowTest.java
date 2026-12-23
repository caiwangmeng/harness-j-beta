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
 *   <li><b>UNKNOWN 保守放行</b>：拿不到锚点（刚重启 / 压缩刚插了 usage=null 的摘要 marker）时
 *       必须判 {@code UNKNOWN}，且 {@code staleToCompact()==false} ——
 *       宁可多压一次，绝不悄悄丢掉一次合法压缩；</li>
 *   <li><b>OVER</b>：锚点用量已顶穿水位 → 仍需压缩（{@code staleToCompact()==false}）；</li>
 *   <li><b>UNDER</b>：前一次压缩的 prune 把 body 砍小、水位回落 → 判 stale、跳过重复压缩。
 *       这条正是"连挤三触发点跑三遍 LLM 摘要"那个根因的收口依据。</li>
 * </ul>
 * 复测有效的前提（body 必须是 {@code buildHistory → HistoryView.normalize} 的产物，与发送同源）
 * 属调用方职责，写在 {@link WindowGauge#measureNow} 的 javadoc 里，不在本单测断言范围内。
 */
class WindowGaugeMeasureNowTest {

    private final Path dir = Path.of(System.getProperty("java.io.tmpdir"));

    /** context=200k, output=8k → usable≈192k，threshold=0.6 → 水位≈115.2k。 */
    private WindowGauge gauge() {
        SessionStore store = new InMemorySessionStore();
        store.create("s1", dir.toString(), "mock");
        ModelLimit limit = new ModelLimit(200_000, 0, 8_000);
        EngineConfig cfg = new EngineConfig("mock", limit, dir, false, false, 6, 1_000L, false,
                EngineConfig.Compaction.defaults());
        return new WindowGauge(store, new EventBus(), cfg);
    }

    private static Message anchored(Message.Usage usage) {
        return Message.assistant("m1").withFinish(Message.FINISH_STOP, usage);
    }

    @Test
    void 无锚点_UNKNOWN_且保守放行() {
        WindowGauge g = gauge();
        WindowGauge.GaugeState s = g.measureNow("s1", List.of(Message.user("u1", "hi")), null);
        assertEquals(WindowGauge.GaugeState.UNKNOWN, s);
        assertFalse(s.staleToCompact(), "UNKNOWN 必须放行压缩（宁可多压，不可丢一次合法压缩）");
    }

    @Test
    void 锚点顶穿水位_OVER() {
        WindowGauge g = gauge();
        // promptTokens=10_000_000 远超任何水位；deltaChars=0（锚点即 body 末尾）
        Message anchor = anchored(new Message.Usage(10_000_000, 0, 0, 0, 0));
        WindowGauge.GaugeState s = g.measureNow("s1", List.of(anchor), anchor);
        assertEquals(WindowGauge.GaugeState.OVER, s);
        assertFalse(s.staleToCompact(), "OVER 仍需压缩，不算 stale");
    }

    @Test
    void 水位回落_UNDER_判stale跳过重复压缩() {
        WindowGauge g = gauge();
        // promptTokens 很小 + body 无增量 → guarded << 水位 → UNDER
        Message anchor = anchored(new Message.Usage(100, 0, 0, 0, 0));
        WindowGauge.GaugeState s = g.measureNow("s1", List.of(anchor), anchor);
        assertEquals(WindowGauge.GaugeState.UNDER, s);
        assertTrue(s.staleToCompact(), "UNDER 即前一次压缩已生效，重复的 pending 压缩应被跳过");
    }
}
