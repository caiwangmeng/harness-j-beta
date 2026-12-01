package dev.harnessj.context;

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
        int reserved = Math.min(20_000, maxOutputTokens);
        int usable = limit != null && limit.context() > 0
                ? limit.context() - reserved
                : Integer.MAX_VALUE;
        int count = usage != null ? usage.total() : 0;
        return count >= usable;
    }

    /**
     * 字符估算 token：英文~4 字符/tk，无真实分词时的水位线依据。[OC token.ts:4][JC F-12]
     */
    public static int estimateTokens(List<Message> msgs) {
        long chars = 0;
        for (Message m : msgs) chars += m.text().length();
        return (int) (chars / 4);
    }

}
