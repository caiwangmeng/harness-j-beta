package dev.harnessj.llm;

import java.time.Duration;

/**
 * 归类后的 LLM 错误。引擎/重试只看类别，不看厂商细节。[JC §2.3][OC message-v2.ts:603-731]
 */
public class LlmException extends RuntimeException {

    public LlmException(String message) {
        super(message);
    }

    public LlmException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * 上下文溢出：永不重试，转压缩路径。[OC retry.ts:69]
     */
    public static final class ContextOverflowError extends LlmException {
        public ContextOverflowError(String message) {
            super(message);
        }
    }

    /**
     * 服务端 5xx：无条件可重试。
     */
    public static final class ServerErrorException extends LlmException {
        public final int status;

        public ServerErrorException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    /**
     * 限流：可重试，携带 retry-after（若响应头给出）。[OC retry.ts:35-66]
     */
    public static final class RateLimitedError extends LlmException {
        public final Duration retryAfter;

        public RateLimitedError(String message, Duration retryAfter) {
            super(message);
            this.retryAfter = retryAfter;
        }
    }

    /**
     * 认证/密钥问题：不可重试，直接终止本轮。
     */
    public static final class AuthError extends LlmException {
        public AuthError(String message) {
            super(message);
        }
    }

    /**
     * 取消：context 已断开。
     */
    public static final class AbortedError extends LlmException {
        public AbortedError(String reason) {
            super("aborted: " + reason);
        }
    }
}
