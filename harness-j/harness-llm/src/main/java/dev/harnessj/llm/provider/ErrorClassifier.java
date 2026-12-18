package dev.harnessj.llm.provider;

import dev.harnessj.common.LlmDefaults;
import dev.harnessj.llm.LlmException;

import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 跨 provider 错误分类。[OC route/executor.ts:234-268, provider-error.ts:4-27]
 * 优先级：context overflow（永不重试，转压缩）&gt; 认证 &gt; 限流 &gt; 5xx &gt; 通用。
 */
public final class ErrorClassifier {

    private static final List<Pattern> OVERFLOW = List.of(
            Pattern.compile("(?i)context.length"),
            Pattern.compile("(?i)prompt.is.too.long"),
            Pattern.compile("(?i)too.many.tokens"),
            Pattern.compile("(?i)exceed(s|ed)?.*(max(imum)?)?.*(token|context|length)"),
            Pattern.compile("(?i)input.length"),
            Pattern.compile("(?i)maximum.context"),
            Pattern.compile("(?i)range.of.input"),
            Pattern.compile("(?i)超.{0,4}(长|出|过)"),
            Pattern.compile("(?i)context.window"),
            Pattern.compile("(?i)1214")); // 智谱"messages 参数非法"常伴超长
    private static final Pattern RATE = Pattern.compile(
            "(?i)(rate.?limit|too.many.requests|throttl|quota.*(exceed|used)|429|overloaded)");

    private ErrorClassifier() {
    }

    public static LlmException classify(int status, Duration retryAfter, String body) {
        String b = body == null ? "" : body;
        if (OVERFLOW.stream().anyMatch(p -> p.matcher(b).find())) {
            return new LlmException.ContextOverflowError(truncate(b));
        }
        if (status == 401 || status == 403 || Pattern.compile("(?i)(invalid|expired).*(api.?key|token|credential)")
                .matcher(b).find()) {
            return new LlmException.AuthError(truncate(b));
        }
        if (status == 429 || RATE.matcher(b).find()) {
            return new LlmException.RateLimitedError(truncate(b), retryAfter);
        }
        if (status >= 500 || status == 0) {
            return new LlmException.ServerErrorException(status, truncate(b));
        }
        return new LlmException("HTTP " + status + ": " + truncate(b));
    }

    private static String truncate(String s) {
        s = s.replaceAll("\\s+", " ").trim();
        int max = LlmDefaults.DEF_ERROR_BODY_MAX_CHARS;
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
