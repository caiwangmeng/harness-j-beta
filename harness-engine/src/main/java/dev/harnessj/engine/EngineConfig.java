package dev.harnessj.engine;

import dev.harnessj.common.ContextDefaults;
import dev.harnessj.common.EngineDefaults;
import dev.harnessj.schema.ModelLimit;

import java.nio.file.Path;

/**
 * 引擎运行配置（由 cli 装配层从 harness.json + 命令行解析而来）。[JC F-22][详细设计 §9/§12]
 */
public record EngineConfig(
        String model,
        ModelLimit limit,
        Path workDir,
        boolean enableThinking,
        boolean planMode,
        int maxTurns,            // 0 = 无硬上限
        long approvalTimeoutMs,  // 高危审批等待上限
        boolean continueLoopOnDeny,
        Compaction compaction    // harness.json 的 compaction 节
) {

    public EngineConfig(String model, ModelLimit limit, Path workDir, boolean enableThinking, boolean planMode,
                        int maxTurns, long approvalTimeoutMs, boolean continueLoopOnDeny) {
        this(model, limit, workDir, enableThinking, planMode, maxTurns, approvalTimeoutMs, continueLoopOnDeny,
                Compaction.defaults());
    }

    public EngineConfig {
        if (compaction == null) compaction = Compaction.defaults();
    }

    public static EngineConfig defaults(Path workDir, String model) {
        return new EngineConfig(model, new ModelLimit(EngineDefaults.DEF_CONTEXT_WINDOW, 0,
                EngineDefaults.DEF_MODEL_OUTPUT_LIMIT), workDir,
                false, false, EngineDefaults.DEF_MAX_TURNS_UNLIMITED, EngineDefaults.DEF_APPROVAL_TIMEOUT_MS, false);
    }

    /** 换模型/限额但保留压缩等其它配置（子智能体继承父配置）。 */
    public EngineConfig withModel(String newModel, ModelLimit newLimit, Path newWorkDir) {
        return new EngineConfig(newModel, newLimit, newWorkDir, enableThinking, planMode, maxTurns,
                approvalTimeoutMs, continueLoopOnDeny, compaction);
    }

    /**
     * 压缩节 {@code compaction{auto,reserved,preserve_recent_tokens,prune,threshold,protect_last_turns,
     * tail_budget_ratio,tail_ceiling_ratio,tail_budget_tokens,tail_ceiling_tokens,
     * view_watermark_ratio,view_protect_turns}}。
     * [OC config.ts compaction][详细设计 §9]
     *
     * @param auto                溢出是否自动触发 LLM 摘要压缩（false 时只能 /compact 手动）
     * @param reservedTokens      溢出判定预留空间；0 = 按 min(默认上限, maxOutputTokens) 计算
     * @param preserveRecentTokens prune 保护的最近 token 数
     * @param prune               循环退出后是否执行机械 prune 轨
     * @param threshold           触发压缩的水位线（占 context 比例）；0=关闭比例口径，纯按 reserved 溢出判定
     * @param protectLastTurns    摘要轨尾部保护轮数下限（floor），≥1 消灭尾部清零；0=纯 token 预算
     * @param tailBudgetRatio     tail 软目标 = usable×该比例
     * @param tailCeilingRatio    tail 保护区上限 ceiling = usable×该比例
     * @param tailBudgetTokens    &gt;0 时覆盖比例，tailBudget 取该绝对 token 值
     * @param tailCeilingTokens   &gt;0 时覆盖比例，ceiling 取该绝对 token 值
     * @param viewWatermarkRatio  视图整形水位 = usable×该比例（token，须&lt;threshold）
     * @param viewProtectTurns    视图整形保护区轮数（最近 N 个 user 轮不整段掩码）
     */
    public record Compaction(boolean auto, int reservedTokens, int preserveRecentTokens, boolean prune,
                             double threshold, int protectLastTurns, double tailBudgetRatio, double tailCeilingRatio,
                             int tailBudgetTokens, int tailCeilingTokens,
                             double viewWatermarkRatio, int viewProtectTurns) {

        /** 兼容旧 10 参构造：视图轨字段取内置默认。 */
        public Compaction(boolean auto, int reservedTokens, int preserveRecentTokens, boolean prune,
                          double threshold, int protectLastTurns, double tailBudgetRatio, double tailCeilingRatio,
                          int tailBudgetTokens, int tailCeilingTokens) {
            this(auto, reservedTokens, preserveRecentTokens, prune, threshold, protectLastTurns,
                    tailBudgetRatio, tailCeilingRatio, tailBudgetTokens, tailCeilingTokens,
                    ContextDefaults.DEF_VIEW_WATERMARK_RATIO, ContextDefaults.DEF_VIEW_PROTECT_TURNS);
        }

        public static Compaction defaults() {
            return new Compaction(true, 0, ContextDefaults.DEF_PRUNE_PROTECT_TOKENS, true,
                    ContextDefaults.DEF_COMPACTION_THRESHOLD, ContextDefaults.DEF_COMPACTION_PROTECT_LAST_TURNS,
                    ContextDefaults.DEF_TAIL_BUDGET_RATIO, ContextDefaults.DEF_TAIL_CEILING_RATIO, 0, 0,
                    ContextDefaults.DEF_VIEW_WATERMARK_RATIO, ContextDefaults.DEF_VIEW_PROTECT_TURNS);
        }

        /** 生效的预留量（供溢出判定与摘要预算共用）。 */
        public int reserved(ModelLimit lim) {
            int maxOut = lim != null ? lim.maxOutputTokens() : EngineDefaults.DEF_RESERVED_OUTPUT_TOKENS;
            return reservedTokens > 0 ? reservedTokens
                    : Math.min(EngineDefaults.DEF_RESERVED_OUTPUT_TOKENS, maxOut);
        }

        /** 视图整形水位（token）：usable×viewWatermarkRatio，含 {@code DEF_VIEW_WATERMARK_MIN_TOKENS} 下限。 */
        public int viewWatermark(ModelLimit lim) {
            int usable = (lim != null && lim.context() > 0)
                    ? lim.context() - reserved(lim) : EngineDefaults.DEF_FALLBACK_CONTEXT_WINDOW;
            if (usable <= 0) usable = EngineDefaults.DEF_FALLBACK_CONTEXT_WINDOW;
            long w = Math.round(usable * viewWatermarkRatio);
            return (int) Math.max(ContextDefaults.DEF_VIEW_WATERMARK_MIN_TOKENS, w);
        }

        /**
         * 生效值一行摘要（观测用）。带上依赖 limit 的两个派生量：预留与视图水位——
         * 排障时真正想知道的就是「运行时到底按哪个数在砍」。
         */
        public String describe(ModelLimit lim) {
            return "auto=" + auto + ",prune=" + prune + ",threshold=" + threshold
                    + ",reserved=" + reserved(lim) + "(cfg=" + reservedTokens + ")"
                    + ",preserveRecent=" + preserveRecentTokens
                    + ",protectLastTurns=" + protectLastTurns
                    + ",tailBudget=" + tailBudgetRatio + "/" + tailBudgetTokens
                    + ",tailCeiling=" + tailCeilingRatio + "/" + tailCeilingTokens
                    + ",viewWatermark=" + viewWatermark(lim) + "(ratio=" + viewWatermarkRatio + ")"
                    + ",viewProtectTurns=" + viewProtectTurns;
        }

        public String describe() {
            return describe(null);
        }
    }
}
