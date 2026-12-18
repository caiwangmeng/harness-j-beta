package dev.harnessj.context;

import dev.harnessj.common.ContextDefaults;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.ModelLimit;

/**
 * 上下文窗口占用快照（观测侧唯一口径）：{@code 锚点(实测 prompt 三桶) + 锚点后未实测文本的动态密度换算}。
 * [OC context-usage.ts:710-717 用 usage 增量校准估算][Codex history.rs:1393 get_total_token_usage]
 *
 * <p>与 {@link Overflow} 同算式：{@link Snapshot#guarded()} 就是判定侧真正拿去和水位线比的数
 * （增量含 1.15 安全余量），{@link Snapshot#used()} 是无余量原值（日志/UI 口径，与 CR-1.4 一致）。
 * 百分比/剩余量一律由快照派生，页面只做除法与上色——数据必须出自后台。
 *
 * <p>窗口未声明（{@code limit.context<=0}）时 {@code known=false} 且水位线记 0：不向外泄 {@code MAX_VALUE}，
 * 也让页面能显示"未声明窗口"而不是误报 0%。[Crush agent.go:ShouldCompact 未知窗口不设限]
 */
public final class ContextMeter {

    private ContextMeter() {
    }

    /**
     * @param anchorTokens 实测锚点 = {@code usage.promptTokens()}（input+cacheRead+cacheWrite，不含 output）；无实测为 0
     * @param deltaChars   锚点之后真正写进 body 的新增字符；无锚点时调用方传整段 body 字符量
     * @param delta        增量原值（无余量，{@code estTokens}）
     * @param used         {@code anchorTokens + delta}：当前占窗口的显示值
     * @param guarded      {@code anchorTokens + 增量×margin}：溢出判定实际使用的值（与 {@link Overflow} 同值）
     * @param limit        生效输入窗口（{@code min(limit.input, limit.context)}，未声明为 0）
     * @param watermark    生效水位线；{@code known=false} 时为 0
     * @param known        模型是否声明了窗口
     * @param estimated    无实测锚点——整段 {@code used} 都由密度估出（页面打「~」）；有锚点时增量部分另由
     *                     {@code delta}/{@code deltaChars} 自证，不额外标记以免噪声
     * @param messages     参与上下文的消息条数（投影视图，非全量历史）
     * @param ratio        当前 chars→tokens 动态密度（无余量原值）
     */
    public record Snapshot(long anchorTokens, long deltaChars, long delta, long used, long guarded,
                           long limit, long watermark, boolean known, boolean estimated,
                           int messages, double ratio) {

        /** 占整窗口的百分比（未声明窗口返回 -1，页面显示为「—」）。 */
        public double percent() {
            return known && limit > 0 ? used * 100.0 / limit : -1;
        }

        /** 距水位线余量（判定值口径；负数=已触线，未声明窗口返回 -1）。 */
        public long headroom() {
            return known ? watermark - guarded : -1;
        }

        /** 已触线/溢出（{@code guarded >= watermark}），与 {@code Overflow.isOverflow} 同判据。 */
        public boolean overWatermark() {
            return known && guarded >= watermark;
        }
    }

    /**
     * 模型真正可用的输入窗口：窗口总量与声明的输入上限取小（有些目录把 input 报得比 context 还大）。
     * [OC compaction.ts:1251 inputWindow]
     */
    public static long inputWindow(ModelLimit limit) {
        if (limit == null) return 0;
        long ctx = Math.max(0, limit.context());
        long in = Math.max(0, limit.input());
        if (in > 0 && ctx > 0) return Math.min(in, ctx);
        return in > 0 ? in : ctx;
    }

    /**
     * 组一个快照。{@code anchor} 为 null 即"还没有任何实测基线"（首轮 / 恢复后未跑过），
     * 此时调用方把整段 body 字符量当增量传进来，全部按密度估，页面据此打「~」标记。
     */
    public static Snapshot measure(Message.Usage anchor, long deltaChars, TokenRatioEstimator est,
                                   ModelLimit limit, int reservedTokens, double threshold, int messages) {
        long anchorTokens = anchor == null ? 0L : anchor.promptTokens();
        long chars = Math.max(0L, deltaChars);
        long delta = est.estTokens(chars);
        // 无实测锚点时基线本身也是估的，判定余量收紧（CTX-01）；判定与观测共用此 guarded。
        double margin = anchor == null ? ContextDefaults.DEF_TOKEN_RATIO_MARGIN_ESTIMATED
                : ContextDefaults.DEF_TOKEN_RATIO_MARGIN;
        long guardedDelta = est.estDeltaWithMargin(chars, margin);
        long wm = Overflow.usableTokens(limit, limit == null ? 0 : limit.maxOutputTokens(),
                reservedTokens, threshold);
        boolean known = wm != Long.MAX_VALUE;
        return new Snapshot(anchorTokens, chars, delta, anchorTokens + delta, anchorTokens + guardedDelta,
                inputWindow(limit), known ? wm : 0L, known, anchor == null,
                messages, est.ratio());
    }
}
