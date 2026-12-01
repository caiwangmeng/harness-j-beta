package dev.harnessj.llm;

import dev.harnessj.common.LlmDefaults;

import java.time.Duration;

/**
 * 重试退避策略。[OC retry.ts:35-95][详细设计 §3.4]
 *
 * <ul>
 *   <li>关掉厂商 SDK 自带重试，统一由此层判定。</li>
 *   <li>ContextOverflowError 永不重试；5xx 无条件重试；限流尊重 retry-after。</li>
 *   <li>无 retry-after：500ms×2^n 封顶 30s。收敛靠 retryable=false，不设次数上限。</li>
 * </ul>
 */
public record RetryPolicy(int maxAttempts, long baseDelayMs, long maxDelayMs) {

    public static RetryPolicy defaults() {
        return new RetryPolicy(LlmDefaults.DEF_RETRY_MAX_ATTEMPTS, LlmDefaults.DEF_RETRY_BASE_DELAY_MS,
                LlmDefaults.DEF_RETRY_MAX_DELAY_MS);
    }

    public boolean retryable(LlmException e) {
        if (e instanceof LlmException.ContextOverflowError) return false;
        if (e instanceof LlmException.AbortedError) return false;
        if (e instanceof LlmException.AuthError) return false;
        if (e instanceof LlmException.ServerErrorException) return true;
        if (e instanceof LlmException.RateLimitedError) return true;
        // 纯文本限流兜底匹配。[OC retry.ts:127-136]
        String m = e.getMessage() == null ? "" : e.getMessage().toLowerCase();
        return m.contains("rate limit") || m.contains("429") || m.contains("too many requests") || m.contains("overloaded");
    }

    /**
     * 第 attempt 次失败后的等待时长（attempt 从 0 起）。
     */
    public Duration delay(LlmException e, int attempt) {
        if (e instanceof LlmException.RateLimitedError rl && rl.retryAfter != null && !rl.retryAfter.isNegative()) {
            return rl.retryAfter;
        }
        long ms = Math.min(maxDelayMs, baseDelayMs << Math.min(attempt, LlmDefaults.DEF_RETRY_BACKOFF_SHIFT_CAP));
        return Duration.ofMillis(ms);
    }

    public boolean shouldGiveUp(int attempt) {
        return attempt >= maxAttempts;
    }
}
