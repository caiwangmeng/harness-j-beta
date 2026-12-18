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

    /**
     * 参与分类判定的错误体上限。provider 的错误体长度<b>不由我们控制</b>：走代理/CDN 时
     * 5xx 常返回整页 HTML（几百 KB 很常见），而这些文本会全量进 {@link #classify} 跑正则。
     *
     * <p>存在的理由是 {@code OVERFLOW} 第 4 个模式串联了两个 {@code .*}，在不匹配的输入上是
     * 多项式级回溯，实测单模式耗时：4KB≈0.56s、16KB≈8.4s、64KB≈110s、256KB&gt;300s 未返回。
     * 该挂死发生在 LLM 调用线程上：无异常、无日志、run 不结束（页面表现为"一直转圈"），
     * 且 {@code ServerErrorException.retryable=true} × {@code maxAttempts=10} 会把它放大到
     * 约 20 分钟——期间取消检查只在重试边界生效，点"停止"也没反应。详见
     * 《自动中断根因定位-20261218》§11。
     *
     * <p>取 16384 而<b>不是</b>复用 {@code LlmDefaults.DEF_ERROR_BODY_MAX_CHARS=400}：后者是给人
     * 看异常消息的截断，不是匹配窗口；网关 HTML 的 {@code message} 可能落在头部样板之后。
     * <b>残余成本实测（本类现值 16384）</b>：最坏形状下单次 {@code classify} 仍需 8~16s ——
     * 闸门只是把「无上界」变成「有上界」，双 {@code .*} 在窗口内依然是二次方。
     * 叠加 {@code maxAttempts=10} 最坏约 2 分钟（改前是 &gt;20 分钟且无法取消）。
     * 若这仍不可接受，两条收敛路径：把本值降到 2048（实测 2K≈0.2s），或改写第 4 个模式
     * 的串联 {@code .*} 为有界间隔。后者需与 {@code ErrorClassifierTest} 一并回归，故未与本改动同批。
     * 溢出关键词总在响应体前部，
     * 故闸门的副作用方向是「>16K 才漏判」——漏判退化成普通 {@code LlmException}（不可重试），
     * 代价是少一次<b>自动</b>压缩，远小于挂死。
     *
     * <p>本闸门一次性覆盖 OVERFLOW / RATE / AUTH 全部模式，因此优于逐个改写正则
     * （后者只治单点，且与闸门同为"漏判"方向，同批改会让漏判难以归因）。
     */
    private static final int CLASSIFY_BODY_CAP = 16_384;

    private ErrorClassifier() {
    }

    public static LlmException classify(int status, Duration retryAfter, String body) {
        // 无界输入先过闸门（见 CLASSIFY_BODY_CAP）：正则判定只看前缀，异常消息另有 truncate。
        String b = body == null ? ""
                : body.length() > CLASSIFY_BODY_CAP ? body.substring(0, CLASSIFY_BODY_CAP) : body;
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
