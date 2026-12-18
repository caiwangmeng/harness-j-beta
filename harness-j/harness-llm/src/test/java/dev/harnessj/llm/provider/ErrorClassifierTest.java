package dev.harnessj.llm.provider;

import dev.harnessj.llm.LlmException;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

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

    /**
     * ReDoS 计时兜底（《自动中断根因定位-20261218》§11）：OVERFLOW 第 4 个模式含串联
     * {@code .*}，在不匹配的超长输入上是多项式回溯——实测无闸门 64KB≈110s、256KB&gt;300s 不返回。
     *
     * <p><b>主护栏是 {@link #gateWindowBoundaryIsObservable()}（毫秒级、确定性）</b>；
     * 本例只是兜底，且必须承认它<b>自己就要跑约 20s</b>：闸门把成本从"无上界"压成
     * "上界 = f(CAP)"，而 CAP=16384 时那个上界本身就是十几秒（双 {@code .*} 在窗口内仍是二次方，
     * 实测 cap→单模式耗时：2048≈0.13s / 4096≈0.58s / 8192≈2.1s / 16384≈9.7s）。
     * 断言取 60s：有闸门约 21s（2.8x 余量，抗机器抖动），无闸门 &gt;110s（必红）。
     */
    @Test
    void hugeErrorBodyIsClassifiedWithinBudget() {
        // 最坏形状：含 "exceed"（激活第 4 个模式的前缀）但无 token/context/length（永不匹配）
        ErrorClassifier.classify(503, null, "Gateway error: quota exceeded while " + "a".repeat(15_000));
        String body = "Gateway error: quota exceeded while processing " + "a".repeat(200_000);
        long t0 = System.nanoTime();
        LlmException e = ErrorClassifier.classify(503, null, body);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertNotNull(e);
        assertTrue(ms < 60_000,
                "classify 耗时 " + ms + "ms 超出 CAP 口径（无闸门实测 >110s）→ CLASSIFY_BODY_CAP 疑似失效");
    }

    /**
     * 闸门是否真的在切——用<b>边界</b>证，比计时便宜且确定（毫秒级）。
     * 关键词在窗口内 → 必须识别；在窗口外 → 必须漏判（这是本改动明确接受的副作用）。
     */
    @Test
    void gateWindowBoundaryIsObservable() {
        String pad = "p{margin:0}" .repeat(12_000);            // ≈75KB，无字面量可回溯 → 快
        String kw = "This model's maximum context length is 8192 tokens";
        // ① 关键词落在 16384 窗口内（前缀虽长但仍在窗内）→ 应识别
        String inWindow = pad.substring(0, 14_000) + kw + pad;
        assertInstanceOf(LlmException.ContextOverflowError.class, ErrorClassifier.classify(400, null, inWindow));
        // ② 关键词整体落在窗口之外 → 只能退化成通用/状态码分类，<b>不得抛、不得挂</b>
        String outWindow = pad + kw;
        LlmException missed = ErrorClassifier.classify(400, null, outWindow);
        assertFalse(missed instanceof LlmException.ContextOverflowError,
                "窗口外的溢出文案应被截断掉（证明闸门生效），实际却识别了 → CAP 可能被调大");
        assertInstanceOf(LlmException.class, missed);
    }

    /** MB 级错误体不得把调用线程钉死（无闸门时实测同类输入 &gt;300s 不返回）。 */
    @Test
    void megabyteBodyStillClassifies() {
        String body = "<html><body>" + "x".repeat(1_000_000) + "</body></html>";
        long t0 = System.nanoTime();
        LlmException e = assertDoesNotThrow(() -> ErrorClassifier.classify(500, null, body));
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 30_000, "MB 级 body 分类超时");
        assertInstanceOf(LlmException.ServerErrorException.class, e);
    }

    /** 闸门不得吃掉判定能力：真实 provider 的溢出文案（含长前缀）仍须识别为溢出。 */
    @Test
    void overflowDetectedDespiteLongPrefix() {
        String htmlPad = "<!DOCTYPE html><html><head><style>" + "p{margin:0}" .repeat(900)
                + "</style></head><body>";   // ≈9.9KB 头部样板，仍在 16K 窗口内
        assertInstanceOf(LlmException.ContextOverflowError.class,
                ErrorClassifier.classify(400, null,
                        htmlPad + "This model's maximum context length is 8192 tokens, however you requested 20000"));
        // 关键词落在窗口之外 → 允许漏判，但必须退化成「不可重试」而不是挂死
        LlmException beyond = ErrorClassifier.classify(400, null,
                "pad".repeat(20_000) + " maximum context length exceeded tokens");
        assertFalse(beyond instanceof LlmException.ContextOverflowError,
                "超出闸门窗口的溢出文案会被漏判（已接受的副作用），但不应抛");
    }

    /** null / 空 body 的老行为不变。 */
    @Test
    void nullAndEmptyBodyStillClassifyByStatus() {
        assertInstanceOf(LlmException.AuthError.class, ErrorClassifier.classify(401, null, null));
        assertInstanceOf(LlmException.ServerErrorException.class, ErrorClassifier.classify(503, null, ""));
    }
}
