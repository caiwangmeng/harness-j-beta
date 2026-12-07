package dev.harnessj.context;

import dev.harnessj.common.EngineDefaults;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.ModelLimit;

/**
 * 上下文溢出判定（量化水位线）。[OC overflow.ts:8-33][详细设计 §4.3 定稿]
 *
 * <p>判定口径：{@code estimated = usage.total() + ceil(deltaChars × ratio × 1.15)} ——
 * 上一轮真实 usage 不放大，只有发送前新增的增量字符按动态密度换算并乘安全余量。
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
     * 发送前预检：已测真实量 + 增量 token 估算（含安全余量）。
     *
     * @param extraTokens {@code TokenRatioEstimator.estDeltaWithMargin(deltaChars)}；无增量传 0
     */
    public static boolean isOverflow(Message.Usage usage, ModelLimit limit, int maxOutputTokens, int reservedTokens,
                                     long extraTokens) {
        // 无已测轮次不判定（压缩摘要等 usage=null 的消息不能当基线，否则会误触发）。
        if (usage == null) return false;
        long count = (long) usage.total() + extraTokens;

        // 溢出阈值 = 上下文长度 - 预留输出token
        long usable = usableTokens(limit, maxOutputTokens, reservedTokens);

        return count >= usable;
    }

    /**
     * 生效水位线：usable = context - reserved（limit 未声明则不设限）。
     */
    public static long usableTokens(ModelLimit limit, int maxOutputTokens, int reservedTokens) {
        // 预留输出token大小。这里有个隐性含义：这个一般也是给模型提取摘要用的，所以不用太大，除非输出大文本场景。
        int reserved = reservedTokens > 0 ? reservedTokens
                : Math.min(EngineDefaults.DEF_RESERVED_OUTPUT_TOKENS, maxOutputTokens);
        return limit != null && limit.context() > 0
                ? (long) limit.context() - reserved
                : Long.MAX_VALUE;
    }

}
