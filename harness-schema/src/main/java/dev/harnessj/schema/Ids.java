package dev.harnessj.schema;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 单调递增 id（毫秒时间戳 + 全局序号），保证字典序即时间序。压缩重排后仍可按 id 定序。[OC]
 */
public final class Ids {

    private static final AtomicLong SEQ = new AtomicLong();

    private Ids() {
    }

    public static String next() {
        return String.format("%013d-%06d", System.currentTimeMillis(), SEQ.incrementAndGet() % 1_000_000L);
    }
}
