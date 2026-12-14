package dev.harnessj.llm;

import dev.harnessj.common.LlmDefaults;
import dev.harnessj.ctx.Ctx;

/**
 * 装饰器：包裹真实 Provider，按 {@link RetryPolicy} 对整轮流式重试。[详细设计 §3.4]
 *
 * <p>注意：重试会重新发起整轮 stream（引擎保证无副作用前置），ContextOverflow 直接上抛交压缩。
 */
public final class RetryingLlmClient implements LlmClient {

    private final LlmClient delegate;
    private final RetryPolicy policy;

    public RetryingLlmClient(LlmClient delegate, RetryPolicy policy) {
        this.delegate = delegate;
        this.policy = policy;
    }

    private static final dev.harnessj.log.Log log = dev.harnessj.log.Logs.get(RetryingLlmClient.class);

    @Override
    public void stream(Ctx ctx, Request req, LlmEventHandler handler) throws LlmException {
        int attempt = 0;
        while (true) {
            if (ctx.isCancelled()) throw new LlmException.AbortedError(ctx.cancelReason());
            try {
                delegate.stream(ctx, req, handler);
                return;
            } catch (LlmException e) {
                boolean canRetry = policy.retryable(e) && !policy.shouldGiveUp(attempt) && !ctx.isCancelled();
                if (!canRetry) {
                    if (attempt > 0 || policy.retryable(e)) {
                        log.with("model", req.model()).error(e, "LLM 调用放弃重试 attempt={} type={}",
                                attempt, e.getClass().getSimpleName());
                    }
                    throw e;
                }
                long delayMs = policy.delay(e, attempt).toMillis();
                log.with("model", req.model())
                        .warn("LLM 调用失败将重试 attempt={} delay={}ms type={} msg={}", attempt + 1, delayMs,
                                e.getClass().getSimpleName(),
                                dev.harnessj.log.Redaction.truncate(String.valueOf(e.getMessage()), 180));
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new LlmException.AbortedError(LlmDefaults.DEF_INTERRUPTED_BACKOFF_REASON);
                }
                attempt++;
            }
        }
    }
}
