package dev.harnessj.context;

import dev.harnessj.common.ContextDefaults;
import dev.harnessj.log.Log;
import dev.harnessj.log.Logs;

/**
 * 动态 Tokenizer：chars→tokens 密度（tokens/char）的指数衰减估算器。[详细设计 §4.3 定稿]
 *
 * <p>不存样本列表，只维护两个 double：
 * <pre>
 * S_t = S_t*λ + promptTokens;  S_c = S_c*λ + promptChars   (λ=0.8)
 * ratio = clamp(S_t / S_c, 0.2, 1.2)
 * 冷启动 S_c=PRIOR(20000), S_t=0.5*PRIOR → 初始 0.5，随样本量自动退让
 * </pre>
 * 分子=usage 的 input+cacheRead+cacheWrite（不含 output/reasoning）；分母=真正写进 body 的文本
 * （{@link PromptSizer}）。短会话由先验 0.5 主导，长会话由真实密度主导，全程 O(1) 内存、无分词依赖。
 * 两个 double 落 session meta（{@code SessionStore.saveRatioState}），重启不回落 0.5。
 */
public final class TokenRatioEstimator {

    private double sTokens;
    private double sChars;

    public TokenRatioEstimator(double sTokens, double sChars) {
        this.sTokens = sTokens;
        this.sChars = sChars;
    }

    public static TokenRatioEstimator coldStart() {
        return new TokenRatioEstimator(
                ContextDefaults.DEF_TOKEN_RATIO_PRIOR_CHARS * ContextDefaults.DEF_TOKEN_RATIO_PRIOR,
                ContextDefaults.DEF_TOKEN_RATIO_PRIOR_CHARS);
    }

    /** 状态对→密度（纯函数，供只持有落盘两 double 的调用方直接换算）。 */
    public static double ratioOf(double sTokens, double sChars) {
        if (sChars <= 0) return ContextDefaults.DEF_TOKEN_RATIO_PRIOR;
        return Math.clamp(sTokens / sChars, ContextDefaults.DEF_TOKEN_RATIO_MIN, ContextDefaults.DEF_TOKEN_RATIO_MAX);
    }

    public double ratio() {
        double r = ratioOf(sTokens, sChars);
        // 顶到钳制边界说明 chars↔tokens 密度估算已经不可信（多为中英混排/超长代码块），
        // 这时溢出判定会系统性偏大或偏小，必须留一条 WARN 供事后复盘。
        if (sChars >= ContextDefaults.DEF_TOKEN_RATIO_MIN_SAMPLE_CHARS
                && (r <= ContextDefaults.DEF_TOKEN_RATIO_MIN || r >= ContextDefaults.DEF_TOKEN_RATIO_MAX)) {
            Log log = Logs.get(TokenRatioEstimator.class);
            if (log.isWarnEnabled() && r != lastWarned) {
                lastWarned = r;
                log.warn("token 密度触边 ratio={} sTokens={} sChars={}（溢出判定可能失准，检查模型分词口径）",
                        r, (long) sTokens, (long) sChars);
            }
        }
        return r;
    }

    private double lastWarned = Double.NaN;

    /**
     * 采样一个 LLM step（粒度=本次请求）。无效样本（promptChars&lt;500 或 promptTokens&lt;=0）直接跳过，
     * 既不加权也不衰减。
     *
     * @param promptChars  本次请求真正写进 body 的文本字符数
     * @param promptTokens usage.input + cacheRead + cacheWrite
     * @return 是否实际计入
     */
    public boolean sample(long promptChars, long promptTokens) {
        if (promptChars < ContextDefaults.DEF_TOKEN_RATIO_MIN_SAMPLE_CHARS || promptTokens <= 0) return false;
        sTokens = sTokens * ContextDefaults.DEF_TOKEN_RATIO_DECAY + promptTokens;
        sChars = sChars * ContextDefaults.DEF_TOKEN_RATIO_DECAY + promptChars;
        return true;
    }

    /** 原值换算（无余量）：tail/prune 预算与日志一律用它。 */
    public static int tokensOf(long chars, double ratio) {
        return ceilTokens(chars * ratio);
    }

    public int estTokens(long chars) {
        return tokensOf(chars, ratio());
    }

    /** 判定侧增量换算：只有增量乘安全余量 1.15，usage.total() 真实值不放大。 */
    public int estDeltaWithMargin(long deltaChars) {
        return estDeltaWithMargin(deltaChars, ContextDefaults.DEF_TOKEN_RATIO_MARGIN);
    }

    /** 指定余量的增量换算：整段估算（无实测锚点）用更紧的 {@code DEF_TOKEN_RATIO_MARGIN_ESTIMATED}（CTX-01）。 */
    public int estDeltaWithMargin(long deltaChars, double margin) {
        return ceilTokens(deltaChars * ratio() * margin);
    }

    public double sTokens() {
        return sTokens;
    }

    public double sChars() {
        return sChars;
    }

    /** 远大于双精度乘积尾差、又远小于 1 个 token 的容差。 */
    private static final double CEIL_EPS = 1e-9;

    /** ceil 并消去浮点尾差（10980×1.15 的二进制积为 12627.000000000002，应得 12627）。 */
    private static int ceilTokens(double v) {
        return (int) Math.ceil(v - CEIL_EPS);
    }
}
