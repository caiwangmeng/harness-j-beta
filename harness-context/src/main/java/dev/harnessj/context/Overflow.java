package dev.harnessj.context;

import dev.harnessj.common.ContextDefaults;
import dev.harnessj.common.EngineDefaults;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.ModelLimit;

import java.util.List;

/**
 * 上下文溢出判定（量化水位线）。[OC overflow.ts:8-33][详细设计 §4.3]
 */
public final class Overflow {

    private Overflow() {
    }

    /**
     * usable = limit>0 ? context - reserved : ...; reserved 默认 min(20k, maxOutput)。
     */
    public static boolean isOverflow(Message.Usage usage, ModelLimit limit, int maxOutputTokens) {
        return isOverflow(usage, limit, maxOutputTokens, 0);
    }

    /**
     * @param reservedTokens 配置显式预留（compaction.reserved）；&lt;=0 时回退 min(默认上限, maxOutputTokens)
     */
    public static boolean isOverflow(Message.Usage usage, ModelLimit limit, int maxOutputTokens, int reservedTokens) {
        // 预留输出token大小。这里有个隐性含义：这个一般也是给模型提取摘要用的，所以不用太大，除非输出大文本场景。
        int reserved = reservedTokens > 0 ? reservedTokens
                : Math.min(EngineDefaults.DEF_RESERVED_OUTPUT_TOKENS, maxOutputTokens);

        // 溢出阈值 = 上下文长度 - 预留输出token
        int usable = limit != null && limit.context() > 0
                ? limit.context() - reserved
                : Integer.MAX_VALUE;

        // 已使用量
        int count = usage != null ? usage.total() : 0;

        return count >= usable;
    }

    /**
     * 字符估算 token：英文~4 字符/tk，无真实分词时的水位线依据。[OC token.ts:4][JC F-12]
     */
    public static int estimateTokens(List<Message> msgs) {
        long chars = 0;
        for (Message m : msgs) chars += m.text().length();
        return (int) (chars / ContextDefaults.DEF_CHARS_PER_TOKEN);
    }

}
