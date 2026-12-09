package dev.harnessj.context;

import dev.harnessj.common.EngineDefaults;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.ModelLimit;

/**
 * 上下文溢出判定（量化水位线）。[OC overflow.ts:8-33][详细设计 §4.3 定稿·修正版]
 *
 * <p>判定口径：{@code estimated = usage.promptTokens() + ceil(deltaChars × ratio × 1.15)}——
 * 基线是上一轮实测的 prompt 三桶（input+cacheRead+cacheWrite），不含 output/reasoning；
 * 增量 = 锚点回放内容 + 其后新增（{@code PromptSizer.deltaSince}，锚点含），换算后乘安全余量。
 * 基线与采样分子同口径，ratio 的"prompt tokens / prompt chars"维度才能直接套用在增量上。
 * tail/prune 预算与日志用无余量原值（{@link TokenRatioEstimator#estTokens}）。
 */
public final class Overflow {

    private Overflow() {
    }

    /**
     * usable = limit>0 ? context - reserved : ...; reserved 默认 min(20k, maxOutput)。
     */
    public static boolean isOverflow(Message.Usage usage, ModelLimit limit, int maxOutputTokens) {
        return isOverflow(usage, limit, maxOutputTokens, 0, 0);
    }

    /**
     * @param reservedTokens 配置显式预留（compaction.reserved）；&lt;=0 时回退 min(默认上限, maxOutputTokens)
     */
    public static boolean isOverflow(Message.Usage usage, ModelLimit limit, int maxOutputTokens, int reservedTokens) {
        return isOverflow(usage, limit, maxOutputTokens, reservedTokens, 0);
    }

    /**
     * 溢出判定。extraTokens=0 即"仅实测基线对比水位线"（流内 Finish 触发点语义：本轮 prompt 自己贴线）。
     *
     * @param extraTokens 发送前增量的换算结果 {@code TokenRatioEstimator.estDeltaWithMargin(deltaChars)}；无增量传 0
     */
    public static boolean isOverflow(Message.Usage usage, ModelLimit limit, int maxOutputTokens, int reservedTokens,
                                     long extraTokens) {
        return isOverflow(usage, limit, maxOutputTokens, reservedTokens, extraTokens, 0.0);
    }

    /**
     * 溢出判定（带比例水位线）。threshold&gt;0 时水位线 = min(context - reserved, context×threshold)，
     * 即"用到 context×threshold 就压"，早于纯溢出触发；&lt;=0 退化为纯 reserved 口径。
     *
     * @param threshold compaction.threshold（0=关闭比例口径，沿用溢出触发）
     */
    public static boolean isOverflow(Message.Usage usage, ModelLimit limit, int maxOutputTokens, int reservedTokens,
                                     long extraTokens, double threshold) {
        // 无已测轮次不判定（压缩摘要等 usage=null 的消息不能当基线，否则会误触发）。
        if (usage == null) return false;
        long count = usage.promptTokens() + extraTokens;

        // 溢出阈值 = min(上下文长度 - 预留输出token, 上下文长度 × threshold)。
        long usable = usableTokens(limit, maxOutputTokens, reservedTokens, threshold);

        return count >= usable;
    }

    /**
     * 生效水位线：usable = context - reserved（limit 未声明则不设限）。
     */
    public static long usableTokens(ModelLimit limit, int maxOutputTokens, int reservedTokens) {
        return usableTokens(limit, maxOutputTokens, reservedTokens, 0.0);
    }

    /**
     * 生效水位线：context - reserved，threshold&gt;0 时再与 context×threshold 取小（比例口径，早触发）。
     */
    public static long usableTokens(ModelLimit limit, int maxOutputTokens, int reservedTokens, double threshold) {
        if (limit == null || limit.context() <= 0) return Long.MAX_VALUE;
        // 预留输出token大小。这里有个隐性含义：这个一般也是给模型提取摘要用的，所以不用太大，除非输出大文本场景。
        int reserved = reservedTokens > 0 ? reservedTokens
                : Math.min(EngineDefaults.DEF_RESERVED_OUTPUT_TOKENS, maxOutputTokens);
        long base = (long) limit.context() - reserved;
        if (threshold > 0) {
            long byRatio = (long) (limit.context() * threshold);
            return Math.min(base, byRatio);
        }
        return base;
    }

}
