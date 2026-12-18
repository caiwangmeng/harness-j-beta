package dev.harnessj.context;

import dev.harnessj.common.EngineDefaults;
import dev.harnessj.schema.ModelLimit;

/**
 * 上下文预算唯一真源（CTX-05/07）：判定、观测与三轨预算共用同一把尺，不再各自从 {@code limit.context()} 派生。
 *
 * <p>usable 基数口径：声明了 {@code input} 时取 {@code min(input, context)}——input 已是纯输入上限，
 * 输出另有 output 上限，不再重复扣 reserved；未声明 input 时退 {@code context - reserved}（用预留近似输入预算）。
 * 窗口未声明（{@code context<=0} 且 {@code input<=0}）时 {@link #usableBase} 返回 0，由调用方决定"不设限"
 * （{@link Overflow}）或兜底窗口（{@code EngineConfig.Compaction}/{@link SummaryCompactor}）。
 */
public final class ContextBudget {

    private ContextBudget() {
    }

    /** 生效输入窗口 = {@code min(input, context)}；未声明为 0。与 {@link ContextMeter#inputWindow} 同源。 */
    public static long inputWindow(ModelLimit limit) {
        return ContextMeter.inputWindow(limit);
    }

    /** usable 基数（token）；窗口未声明返回 0。 */
    public static long usableBase(ModelLimit limit, int reservedTokens) {
        if (limit == null) return 0;
        long ctx = Math.max(0, limit.context());
        long in = Math.max(0, limit.input());
        if (in > 0) return ctx > 0 ? Math.min(in, ctx) : in;
        if (ctx <= 0) return 0;
        return Math.max(0, ctx - reservedTokens);
    }

    /** 生效预留：显式 {@code reserved>0} 优先，否则 {@code min(默认上限, maxOutputTokens)}。 */
    public static int reserved(int reservedTokens, int maxOutputTokens) {
        return reservedTokens > 0 ? reservedTokens
                : Math.min(EngineDefaults.DEF_RESERVED_OUTPUT_TOKENS, maxOutputTokens);
    }
}
