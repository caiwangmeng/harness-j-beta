package dev.harnessj.engine;

import dev.harnessj.common.EngineDefaults;
import dev.harnessj.common.prompts.EnginePrompts;
import dev.harnessj.log.Log;
import dev.harnessj.log.Logs;
import dev.harnessj.schema.Ids;
import dev.harnessj.schema.Message;
import dev.harnessj.store.SessionStore;

/**
 * 「提前交卷」簇：模型自回 end_turn、零工具、正文只是一句计划，run 就此停在半路。
 * 详细决策依据（判点选择 / 长度阈值 / V1·V2 实测 / 副作用裁决）见
 * {@code 文档/暂时不确定/20261224_提前交卷nudge-观测轨与副作用裁决.md}。
 *
 * <p>本类是 {@code AgentEngine} 的引擎级单例协作者（生命周期 == 引擎），不持有 per-run
 * 状态 —— 那些都在 {@link RunState} 的 lastStep* 字段上，跨 run 残留会串会话。
 */
final class PrematureStopWatcher {

    private static final Log log = Logs.get("dev.harnessj.premature");

    private final SessionStore store;
    private final boolean nudgeEnabled;

    PrematureStopWatcher(SessionStore store, EngineConfig config) {
        this.store = store;
        this.nudgeEnabled = config != null && config.prematureStopNudge();
    }

    /**
     * 每步收尾自记（{@code streamOnce} 调用）。
     *
     * <p>必须由步内交出来，不能在决策点回读消息对象：{@code Message.withParts} 是整段替换，
     * Phase2 不产文本时 Phase1 的计划句已被抹掉（全库 {@code (reasoning,无text,tool)} 652 条
     * vs {@code (reasoning,text,tool)} 428 条）。慢思考 Phase1 也会调本方法，但 Phase2 必在其后
     * 再调一次，决策点读到的始终是 Phase2 的值。
     */
    void onStep(RunState rs, CharSequence text, Message.Usage usage, String providerFinish, boolean hadCalls) {
        rs.lastStepTextChars = text == null ? 0 : text.length();
        rs.lastStepTail = EngineSupport.tail64(text);
        rs.lastStepOutput = usage == null ? 0 : usage.output();
        rs.lastProviderFinish = providerFinish;
        if (hadCalls) rs.toolSteps++;
    }

    /**
     * 命中「提前交卷」形状则留痕；开关打开时再注入一条 nudge 并返回 true（调用方 {@code continue}）。
     *
     * <p>判点必须在 {@code !hadCalls} 分支而非收口事件层：慢思考的 Phase1 规划轮同为
     * stop+零工具，实测占该类事件的 42%，挂事件层就把规划轮误判成交卷。
     *
     * <p>长度阈值见 {@link EngineDefaults#DEF_PREMATURE_STOP_MAX_CHARS}；文本启发式已否决
     * （催更样本全部以「。」结尾）。
     *
     * <p>{@code output>0} 只挡 mock 的脚本耗尽兜底，<b>挡不住正常结束的脚本</b> ——
     * 实测最后一步给的是 {@code Usage(6,1,…)}，形状与真实交卷完全同貌。故 mock 隔离靠开关，
     * 不靠这里的判据（详见文档 §三）。
     *
     * @return true = 已注入 nudge，调用方必须 {@code continue} 回循环顶重判
     */
    boolean detectAndNudge(String sessionId, int turn, boolean lastStep, RunState rs) {
        if (lastStep || rs.lastStepTextChars < 0 || rs.toolSteps == 0
                || rs.lastStepOutput == 0
                || !Message.FINISH_STOP.equals(rs.lastFinish)
                || rs.lastStepTextChars > EngineDefaults.DEF_PREMATURE_STOP_MAX_CHARS) {
            return false;
        }
        rs.prematureDetections++;
        String tail = rs.lastStepTail == null ? "" : rs.lastStepTail;
        // 三档标注不参与判定（plan 召回仅 3/5，当硬条件会漏 40%），只为第 2 步攒裁决数据。
        boolean asking = EngineSupport.isAsking(tail);
        boolean plan = EngineSupport.isPlanTail(tail);
        boolean concl = EngineSupport.isConclusionTail(tail);
        // 豁免：征询句被顶 = 越权写操作；结论句被顶 = 纯浪费。两者都是"合法短收尾"。
        boolean exempt = asking || concl;
        boolean nudged = nudgeEnabled && !exempt
                && rs.prematureDetections <= EngineDefaults.DEF_PREMATURE_STOP_NUDGE_LIMIT;
        try {
            store.appendEvent(sessionId, "premature_stop_detected",
                    EngineSupport.obj("turn", turn, "chars", rs.lastStepTextChars,
                            "output", rs.lastStepOutput, "toolSteps", rs.toolSteps,
                            "providerFinish", rs.lastProviderFinish,
                            "asking", asking, "plan", plan, "concl", concl,
                            "exempt", exempt, "nudged", nudged, "tail", tail));
        } catch (Exception ignore) {
            // 观测写失败不影响推理链路
        }
        // 首条打 WARN，之后只累加计数与写事件：steering 会让同一 run 多次命中，全打就刷没日志。
        if (rs.prematureDetections == 1) {
            log.session(sessionId).with("turn", turn)
                    .warn("疑似提前交卷：end_turn 且零工具，正文 {} 字符（本 run 已出工具 {} 步，"
                                    + "turn={}）尾句={} 征询={} 计划={} 结论={} 已补发={}",
                            rs.lastStepTextChars, rs.toolSteps, turn, tail, asking, plan, concl, nudged);
        }
        if (!nudged) return false;
        store.appendMessage(sessionId, Message.engineUser(Ids.next(),
                EnginePrompts.PREMATURE_STOP_NUDGE));
        return true;
    }
}
