package dev.harnessj.engine;

import dev.harnessj.common.ContextDefaults;
import dev.harnessj.common.EngineDefaults;
import dev.harnessj.context.ContextBudget;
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
        Compaction compaction,   // harness.json 的 compaction 节
        boolean prematureStopNudge
) {

    public EngineConfig(String model, ModelLimit limit, Path workDir, boolean enableThinking, boolean planMode,
                        int maxTurns, long approvalTimeoutMs, boolean continueLoopOnDeny) {
        this(model, limit, workDir, enableThinking, planMode, maxTurns, approvalTimeoutMs, continueLoopOnDeny,
                Compaction.defaults(), false);
    }

    public EngineConfig(String model, ModelLimit limit, Path workDir, boolean enableThinking, boolean planMode,
                        int maxTurns, long approvalTimeoutMs, boolean continueLoopOnDeny, Compaction compaction) {
        this(model, limit, workDir, enableThinking, planMode, maxTurns, approvalTimeoutMs, continueLoopOnDeny,
                compaction, false);
    }

    public EngineConfig {
        if (compaction == null) compaction = Compaction.defaults();
    }

    public static EngineConfig defaults(Path workDir, String model) {
        return new EngineConfig(model, new ModelLimit(EngineDefaults.DEF_CONTEXT_WINDOW, 0,
                EngineDefaults.DEF_MODEL_OUTPUT_LIMIT), workDir,
                false, false, EngineDefaults.DEF_MAX_TURNS_UNLIMITED, EngineDefaults.DEF_APPROVAL_TIMEOUT_MS, false);
    }

    /**
     * 换模型/限额但保留其它配置（含 prematureStopNudge —— 本方法只管换模型，
     * 顺手关掉别处的开关就是越权）。
     *
     * <p>注：全工程当前<b>零调用者</b>（2026-12-25 实测 grep）。子引擎不复用它，
     * 走的是 {@code AgentEngine.subagent} 自己 new 一条 config。也就是说这个"继承父配置"
     * 的语义承诺从未被任何调用方兑现过；改它之前先确认真的有人用，别在这儿修死代码。
     */
    public EngineConfig withModel(String newModel, ModelLimit newLimit, Path newWorkDir) {
        return new EngineConfig(newModel, newLimit, newWorkDir, enableThinking, planMode, maxTurns,
                approvalTimeoutMs, continueLoopOnDeny, compaction, prematureStopNudge);
    }

    /**
     * 压缩节 {@code compaction{auto,reserved,preserve_recent_tokens,prune,threshold,protect_last_turns,
     * tail_budget_ratio,tail_ceiling_ratio,tail_budget_tokens,tail_ceiling_tokens,
     * view_watermark_ratio,view_protect_turns,prune_protect_ratio}}。
     * [OC config.ts compaction][详细设计 §9]
     *
     * @param auto                溢出是否自动触发 LLM 摘要压缩（false 时只能 /compact 手动）
     * @param reservedTokens      溢出判定预留空间；0 = 按 min(默认上限, maxOutputTokens) 计算
     * @param preserveRecentTokens prune 保护区绝对值覆盖；&gt;0 时优先于 pruneProtectRatio；0=走比例
     * @param prune               循环退出后是否执行机械 prune 轨
     * @param threshold           触发压缩的水位线（占 usable 比例）；0=关闭比例口径，纯按 reserved 溢出判定
     * @param protectLastTurns    摘要轨尾部保护轮数下限（floor），≥1 消灭尾部清零；0=纯 token 预算
     * @param tailBudgetRatio     tail 软目标 = usable×该比例
     * @param tailCeilingRatio    tail 保护区上限 ceiling = usable×该比例
     * @param tailBudgetTokens    &gt;0 时覆盖比例，tailBudget 取该绝对 token 值
     * @param tailCeilingTokens   &gt;0 时覆盖比例，ceiling 取该绝对 token 值
     * @param viewWatermarkRatio  视图整形水位 = usable×该比例（token，须&lt;threshold）
     * @param viewProtectTurns    视图整形保护区轮数（最近 N 个 user 轮不整段掩码）
     * @param pruneProtectRatio   prune 保护区 = usable×该比例
     */
    public record Compaction(boolean auto, int reservedTokens, int preserveRecentTokens, boolean prune,
                             double threshold, int protectLastTurns, double tailBudgetRatio, double tailCeilingRatio,
                             int tailBudgetTokens, int tailCeilingTokens,
                             double viewWatermarkRatio, int viewProtectTurns, double pruneProtectRatio) {

        public static Compaction defaults() {
            return new Compaction(true, 0, 0, true,
                    ContextDefaults.DEF_COMPACTION_THRESHOLD, ContextDefaults.DEF_COMPACTION_PROTECT_LAST_TURNS,
                    ContextDefaults.DEF_TAIL_BUDGET_RATIO, ContextDefaults.DEF_TAIL_CEILING_RATIO, 0, 0,
                    ContextDefaults.DEF_VIEW_WATERMARK_RATIO, ContextDefaults.DEF_VIEW_PROTECT_TURNS,
                    ContextDefaults.DEF_PRUNE_PROTECT_RATIO);
        }

        /** 生效的预留量（供溢出判定与摘要预算共用）。 */
        public int reserved(ModelLimit lim) {
            int maxOut = lim != null ? lim.maxOutputTokens() : EngineDefaults.DEF_RESERVED_OUTPUT_TOKENS;
            return ContextBudget.reserved(reservedTokens, maxOut);
        }

        /** usable（token）：出自 {@link ContextBudget#usableBase}（声明 input 取 min(input,context)，否则 context-reserved），
         *  无 limit 时退兜底窗口。全压缩口径的统一基数（CTX-05）。 */
        public int usable(ModelLimit lim) {
            long base = ContextBudget.usableBase(lim, reserved(lim));
            if (base <= 0) return EngineDefaults.DEF_FALLBACK_CONTEXT_WINDOW;
            return (int) Math.min(base, Integer.MAX_VALUE);
        }

        /**
         * 视图整形水位（token）：usable×viewWatermarkRatio，夹在 {@code [DEF_VIEW_WATERMARK_MIN_TOKENS, usable]}。
         * 下限也不得超过 usable——否则极小窗口（usable&lt;下限）水位顶到窗口之上，视图轨整段失效。
         */
        public int viewWatermark(ModelLimit lim) {
            int usable = usable(lim);
            long w = Math.round(usable * viewWatermarkRatio);
            return (int) Math.min(usable, Math.max(ContextDefaults.DEF_VIEW_WATERMARK_MIN_TOKENS, w));
        }

        /**
         * prune 最近保护区（token）：{@code preserve_recent_tokens>0} 用绝对值覆盖，否则 usable×pruneProtectRatio。
         * 与摘要/视图轨同基数 usable，不再是钉死的 40k（P1-3/4：统一口径）。
         */
        public int pruneProtect(ModelLimit lim) {
            if (preserveRecentTokens > 0) return preserveRecentTokens;
            return (int) Math.max(1, Math.round(usable(lim) * pruneProtectRatio));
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
                    + ",viewProtectTurns=" + viewProtectTurns
                    + ",pruneProtect=" + pruneProtect(lim) + "(ratio=" + pruneProtectRatio
                    + ",cfg=" + preserveRecentTokens + ")";
        }

        public String describe() {
            return describe(null);
        }
    }
}
