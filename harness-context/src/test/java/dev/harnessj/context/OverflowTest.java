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
}
