package dev.harnessj.context;

import dev.harnessj.schema.Message;
import dev.harnessj.schema.ModelLimit;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 定稿方案逐格复算：λ=0.8、先验(10000,20000)、clamp[0.2,1.2]、判定余量 1.15 只乘增量。
 */
class TokenRatioEstimatorTest {

    @Test
    void 冷启动等于先验050() {
        TokenRatioEstimator e = TokenRatioEstimator.coldStart();
        assertEquals(10_000, e.sTokens(), 1e-9);
        assertEquals(20_000, e.sChars(), 1e-9);
        assertEquals(0.5, e.ratio(), 1e-9);
    }

    @Test
    void 方案表格逐样本回放() {
        TokenRatioEstimator e = TokenRatioEstimator.coldStart();

        assertTrue(e.sample(3_000, 750));
        assertEquals(8_750, e.sTokens(), 1e-9);
        assertEquals(19_000, e.sChars(), 1e-9);
        assertEquals(0.461, e.ratio(), 0.001);

        assertTrue(e.sample(1_000, 300));
        assertEquals(7_300, e.sTokens(), 1e-9);
        assertEquals(16_200, e.sChars(), 1e-9);
        assertEquals(0.451, e.ratio(), 0.001);

        assertTrue(e.sample(20_000, 6_000));
        assertEquals(11_840, e.sTokens(), 1e-9);
        assertEquals(32_960, e.sChars(), 1e-9);
        assertEquals(0.359, e.ratio(), 0.001);

        assertTrue(e.sample(29_000, 10_800));
        assertEquals(20_272, e.sTokens(), 1e-9);
        assertEquals(55_368, e.sChars(), 1e-9);
        assertEquals(0.366, e.ratio(), 0.001);
    }

    @Test
    void 无效样本直接跳过既不加权也不衰减() {
        TokenRatioEstimator e = TokenRatioEstimator.coldStart();
        assertFalse(e.sample(499, 500));       // 分母不足 500 字符
        assertFalse(e.sample(500, 0));          // 分子非正
        assertFalse(e.sample(60_000, -5));
        assertEquals(10_000, e.sTokens(), 1e-9);
        assertEquals(20_000, e.sChars(), 1e-9);
    }

    @Test
    void 密度钳制在区间内() {
        TokenRatioEstimator hi = TokenRatioEstimator.coldStart();
        hi.sample(500, 100_000);
        assertEquals(1.2, hi.ratio(), 1e-9);
        TokenRatioEstimator lo = TokenRatioEstimator.coldStart();
        lo.sample(100_000, 501);
        assertEquals(0.2, lo.ratio(), 1e-9);
    }

    @Test
    void 增量换算_原值无余量判定含115() {
        // ratio 恰为 0.366 的状态对（方案示例口径）
        TokenRatioEstimator e = new TokenRatioEstimator(366, 1_000);
        // 原值：30000×0.366 = 10980
        assertEquals(10_980, e.estTokens(30_000));
        // 判定：10980×1.15 = 12627（浮点尾差必须落在 ceil 之下）
        assertEquals(12_627, e.estDeltaWithMargin(30_000));
    }

    @Test
    void 方案端到端示例_第5步触发压缩() {
        // context=200000, reserved=20000 → usable=180000
        ModelLimit limit = new ModelLimit(200_000, 0, 64_000);
        assertEquals(180_000, Overflow.usableTokens(limit, 64_000, 20_000, 0.0));

        TokenRatioEstimator e = TokenRatioEstimator.coldStart();
        e.sample(3_000, 750);
        e.sample(1_000, 300);
        e.sample(20_000, 6_000);
        e.sample(29_000, 10_800);

        // 上一轮实测 prompt=170000（output/reasoning 不入基线）：无增量时不溢出
        Message.Usage usage = new Message.Usage(170_000, 500, 0, 0, 0);
        assertFalse(Overflow.isOverflow(usage, limit, 64_000, 20_000, 0, 0.0));

        // 新工具输出等增量 deltaChars=30000 → 判定溢出（原值 170000+10984=180984 亦已越线，未漏判）
        long delta = 30_000;
        assertTrue(Overflow.isOverflow(usage, limit, 64_000, 20_000, e.estDeltaWithMargin(delta), 0.0));
        assertTrue(Overflow.isOverflow(usage, limit, 64_000, 20_000, e.estTokens(delta), 0.0));
    }

    @Test
    void 判定只在边界差之毫厘时依赖余量() {
        ModelLimit limit = new ModelLimit(200_000, 0, 64_000);
        Message.Usage usage = new Message.Usage(170_000, 10, 0, 0, 0); // prompt=170000
        TokenRatioEstimator e = new TokenRatioEstimator(366, 1_000);       // ratio=0.366
        // deltaChars=27050：原值 9901 → 179901 未越线；×1.15=11386 → 181386 越线（余量兜住漏判）
        assertFalse(Overflow.isOverflow(usage, limit, 64_000, 20_000, e.estTokens(27_050), 0.0));
        assertTrue(Overflow.isOverflow(usage, limit, 64_000, 20_000, e.estDeltaWithMargin(27_050), 0.0));
    }

    @Test
    void 状态对纯函数换算() {
        double[] st = {20_272, 55_368};
        assertEquals(0.366, TokenRatioEstimator.ratioOf(st[0], st[1]), 0.001);
        // 无状态（从未采样/列值无效）由调用方按冷启动处理；sChars<=0 一律回退先验
        assertEquals(0.5, TokenRatioEstimator.ratioOf(0, 0), 1e-9);
    }
}
