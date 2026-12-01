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
                if (!canRetry) throw e;
                try {
                    Thread.sleep(policy.delay(e, attempt).toMillis());
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new LlmException.AbortedError(LlmDefaults.DEF_INTERRUPTED_BACKOFF_REASON);
                }
                attempt++;
            }
        }
    }
}
