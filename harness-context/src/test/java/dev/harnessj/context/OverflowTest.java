package dev.harnessj.context;

import dev.harnessj.schema.Message;
import dev.harnessj.schema.ModelLimit;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * compaction.reserved 直接决定溢出水位线（harness.json 的 compaction 节）。
 */
class OverflowTest {

    private static final ModelLimit LIMIT = new ModelLimit(10_000, 0, 2_000);
    private static final Message.Usage USAGE = new Message.Usage(9_000, 10, 0, 0, 0);

    @Test
    void 未配置reserved时按min默认上限与maxOutput() {
        // maxOutputTokens=min(2000,32000)=2000 → reserved=min(40000,2000)=2000 → usable=8000 → 已溢出
        assertTrue(Overflow.isOverflow(USAGE, LIMIT, LIMIT.maxOutputTokens()));
        assertFalse(Overflow.isOverflow(new Message.Usage(7_000, 10, 0, 0, 0), LIMIT, LIMIT.maxOutputTokens()));
    }

    @Test
    void 配置reserved可放宽水位线() {
        // 默认口径 reserved=min(40000,2000)=2000 → usable=8000 → 9010 已溢出
        assertTrue(Overflow.isOverflow(USAGE, LIMIT, LIMIT.maxOutputTokens()));
        // 配置 reserved=500 → usable=9500 → 同一 usage 不再算溢出
        assertFalse(Overflow.isOverflow(USAGE, LIMIT, LIMIT.maxOutputTokens(), 500));
    }

    @Test
    void reserved放大则水位线更紧() {
        assertFalse(Overflow.isOverflow(new Message.Usage(9_000, 10, 0, 0, 0), LIMIT,
                LIMIT.maxOutputTokens(), 500));      // usable=9500 > 9010
        assertTrue(Overflow.isOverflow(new Message.Usage(9_000, 10, 0, 0, 0), LIMIT,
                LIMIT.maxOutputTokens(), 1_500));     // usable=8500 < 9010
    }

    @Test
    void 增量token并入判定_边界精确() {
        // usable=8000；usage.total()=7500 本体未越线
        Message.Usage u = new Message.Usage(7_000, 500, 0, 0, 0);
        assertFalse(Overflow.isOverflow(u, LIMIT, LIMIT.maxOutputTokens(), 0));
        assertTrue(Overflow.isOverflow(u, LIMIT, LIMIT.maxOutputTokens(), 0, 500));   // 8000 ≥ 8000
        assertFalse(Overflow.isOverflow(u, LIMIT, LIMIT.maxOutputTokens(), 0, 499));  // 7999 < 8000
    }

    @Test
    void 无真实usage不判定_增量不能凭空触发() {
        // 压缩摘要等 usage=null 的 assistant 不能当基线（否则压缩刚完又被增量误触发）。
        assertFalse(Overflow.isOverflow(null, LIMIT, LIMIT.maxOutputTokens(), 0, 999_999));
    }
}
