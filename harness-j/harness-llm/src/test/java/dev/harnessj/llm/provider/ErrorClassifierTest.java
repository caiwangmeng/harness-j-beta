package dev.harnessj.llm.provider;

import dev.harnessj.llm.LlmException;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;

class ErrorClassifierTest {

    @Test
    void overflowNeverRetried() {
        assertInstanceOf(LlmException.ContextOverflowError.class,
                ErrorClassifier.classify(200, null, "This model's maximum context length is 8192 tokens"));
    }

    @Test
    void statusCodes() {
        assertInstanceOf(LlmException.AuthError.class, ErrorClassifier.classify(401, null, "bad key"));
        assertInstanceOf(LlmException.RateLimitedError.class,
                ErrorClassifier.classify(429, Duration.ofSeconds(3), "{}"));
        assertInstanceOf(LlmException.ServerErrorException.class, ErrorClassifier.classify(503, null, "oops"));
    }
}
