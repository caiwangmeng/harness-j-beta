package dev.harnessj.context;

import dev.harnessj.schema.Message;
import dev.harnessj.schema.ModelLimit;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
        assertTrue(Overflow.isOverflow(USAGE, LIMIT, LIMIT.maxOutputTokens(), 0, 0, 0.0));
        assertFalse(Overflow.isOverflow(new Message.Usage(7_000, 10, 0, 0, 0), LIMIT,
                LIMIT.maxOutputTokens(), 0, 0, 0.0));
    }

    @Test
    void 配置reserved可放宽水位线() {
        // 默认口径 reserved=min(40000,2000)=2000 → usable=8000 → prompt=9000 已溢出
        assertTrue(Overflow.isOverflow(USAGE, LIMIT, LIMIT.maxOutputTokens(), 0, 0, 0.0));
        // 配置 reserved=500 → usable=9500 → 同一 usage 不再算溢出
        assertFalse(Overflow.isOverflow(USAGE, LIMIT, LIMIT.maxOutputTokens(), 500, 0, 0.0));
    }

    @Test
    void reserved放大则水位线更紧() {
        assertFalse(Overflow.isOverflow(new Message.Usage(9_000, 10, 0, 0, 0), LIMIT,
                LIMIT.maxOutputTokens(), 500, 0, 0.0));    // usable=9500 > 9000
        assertTrue(Overflow.isOverflow(new Message.Usage(9_000, 10, 0, 0, 0), LIMIT,
                LIMIT.maxOutputTokens(), 1_500, 0, 0.0));  // usable=8500 < 9000
    }

    @Test
    void 增量token并入判定_边界精确() {
        // usable=8000；基线 promptTokens=7000 未越线
        Message.Usage u = new Message.Usage(7_000, 500, 0, 0, 0);
        assertFalse(Overflow.isOverflow(u, LIMIT, LIMIT.maxOutputTokens(), 0, 0, 0.0));
        assertTrue(Overflow.isOverflow(u, LIMIT, LIMIT.maxOutputTokens(), 0, 1_000, 0.0));   // 8000 ≥ 8000
        assertFalse(Overflow.isOverflow(u, LIMIT, LIMIT.maxOutputTokens(), 0, 999, 0.0));    // 7999 < 8000
    }

    @Test
    void 基线只取prompt三桶_output与reasoning不污染() {
        // 生成量再大也不进基线：output/reasoning 要么不回放进 body（reasoning），
        // 要么将以"锚点重放"身份计入增量（output）——含进基线即双计。
        Message.Usage bigGen = new Message.Usage(7_000, 9_000, 3_000, 0, 0); // total=19000, prompt=7000
        assertFalse(Overflow.isOverflow(bigGen, LIMIT, LIMIT.maxOutputTokens(), 0, 0, 0.0));
        // cacheRead/cacheWrite 是真实 prompt 占用，必须计入基线
        Message.Usage cached = new Message.Usage(3_000, 10, 0, 5_000, 1_000); // prompt=9000
        assertTrue(Overflow.isOverflow(cached, LIMIT, LIMIT.maxOutputTokens(), 0, 0, 0.0));
    }

    @Test
    void 无真实usage不判定_增量不能凭空触发() {
        // 压缩摘要等 usage=null 的 assistant 不能当基线（否则压缩刚完又被增量误触发）。
        assertFalse(Overflow.isOverflow(null, LIMIT, LIMIT.maxOutputTokens(), 0, 999_999, 0.0));
    }

    @Test
    void threshold_比例水位线早于溢出触发() {
        // base=usable=8000，threshold=0.6 → 8000×0.6=4800（早于 8000 溢出）：5000 即算溢出，4000 不算。
        assertEquals(4_800, Overflow.usableTokens(LIMIT, LIMIT.maxOutputTokens(), 0, 0.6));
        assertTrue(Overflow.isOverflow(new Message.Usage(5_000, 10, 0, 0, 0), LIMIT,
                LIMIT.maxOutputTokens(), 0, 0, 0.6));
        assertFalse(Overflow.isOverflow(new Message.Usage(4_000, 10, 0, 0, 0), LIMIT,
                LIMIT.maxOutputTokens(), 0, 0, 0.6));
    }

    @Test
    void threshold_基数为usable且只收紧不放松水位线() {
        // threshold=0.9 → base(8000)×0.9=7200（比溢出线 8000 更早，符合"早触发"）。
        assertEquals(7_200, Overflow.usableTokens(LIMIT, LIMIT.maxOutputTokens(), 0, 0.9));
        // threshold=1.2 → 8000×1.2=9600 > base → 取小回 8000（只收紧不放松）。
        assertEquals(8_000, Overflow.usableTokens(LIMIT, LIMIT.maxOutputTokens(), 0, 1.2));
        // threshold=0（关闭）→ 退化纯 reserved 口径。
        assertEquals(8_000, Overflow.usableTokens(LIMIT, LIMIT.maxOutputTokens(), 0, 0.0));
    }

    @Test
    void 声明input时水位按input且不扣reserved_CTX05() {
        // input=100000 已是纯输入上限：usable=min(input,context)=100000，不再扣 reserved（即便配了 20000）。
        ModelLimit l = new ModelLimit(200_000, 100_000, 8_000);
        assertEquals(100_000, Overflow.usableTokens(l, l.maxOutputTokens(), 20_000, 0.0));
        assertEquals(60_000, Overflow.usableTokens(l, l.maxOutputTokens(), 20_000, 0.6));
        // 判定按 input：90000 < 100000 不溢出；100000 触线（若按 context-reserved=180000 则会漏判）。
        assertFalse(Overflow.isOverflow(new Message.Usage(90_000, 10, 0, 0, 0), l,
                l.maxOutputTokens(), 20_000, 0, 0.0));
        assertTrue(Overflow.isOverflow(new Message.Usage(100_000, 10, 0, 0, 0), l,
                l.maxOutputTokens(), 20_000, 0, 0.0));
    }

    @Test
    void input比context大时取小_CTX05() {
        ModelLimit l = new ModelLimit(100_000, 200_000, 8_000);
        assertEquals(100_000, Overflow.usableTokens(l, l.maxOutputTokens(), 20_000, 0.0));
    }
}
