package dev.harnessj.context;

import dev.harnessj.schema.Message;
import dev.harnessj.schema.Part;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 引擎注入不得占用「真人轮」名额 —— 保护区/tail 判据的回归。
 *
 * <p>背景：注入（doom-loop 提醒、压缩续跑提示、子任务报告、压缩 marker）都以
 * {@code role=USER + toolCallId=null} 落库，而旧判据正是 {@code role==USER && !isObservation()}，
 * 于是每条注入都白占一轮。后果不是"早期问题被挤出去"（那本该被摘要，属设计意图），
 * 而是<b>最近一轮真人提问被挤进 head</b> —— 模型下一轮看到的"当前任务"里丢了用户最新那句。
 *
 * <p>本测试用「注入 vs 等量 observation」做对照：两者消息数与文本长度相同，唯一差别是 origin。
 * 若边界随 origin 移动，就证明注入确为致因（而不是"尾部消息多了所以自然外推"）。
 */
class InjectionTurnTest {

    /** 结构：GOAL 真人轮 → 4 个真人往返轮 → 尾部 inj 条引擎注入。 */
    private static List<Message> history(int inj, boolean asUserPart) {
        List<Message> h = new ArrayList<>();
        h.add(Message.user("u0", "GOAL 用户最初的问题 " + "x".repeat(40)));
        for (int i = 0; i < 4; i++) {
            h.add(Message.user("u" + (i + 1), "真人追问轮" + i + " " + "y".repeat(120)));
            h.add(new Message("as" + i, Message.Role.ASSISTANT, null,
                    List.of(new Part.Text("a" + i, false),
                            new Part.ToolCallPart("c" + i, "bash", "{\"command\":\"ls\"}",
                                    new Part.ToolState.Completed(1L, 2L, "out"))),
                    null, null, false, 1));
            h.add(Message.observation("o" + i, "c" + i, "z".repeat(600)));
        }
        for (int i = 0; i < inj; i++) {
            String txt = "[harness-j 防死循环提醒] 注入" + i + " " + "w".repeat(60);
            if (asUserPart) h.add(Message.engineUser("inj" + i, txt));
            else h.add(Message.observation("injOb" + i, "call" + i, txt));
        }
        return h;
    }

    /** 最后一个真人轮下标（按修复后判据）。 */
    private static int lastHumanIdx(List<Message> h) {
        for (int i = h.size() - 1; i >= 0; i--) if (h.get(i).isHumanTurn()) return i;
        return -1;
    }

    /**
     * 最后一个<b>真正</b>的真人提问下标（按文本识别，不依赖判据）。
     * 旧语义用例里必须用它：那时注入会被 {@code isHumanTurn()} 算成真人轮（＝缺陷本身），
     * 用判据自己去找"真人轮"等于用被测代码验证被测代码。
     */
    private static int lastRealHumanIdx(List<Message> h) {
        for (int i = h.size() - 1; i >= 0; i--) {
            Message m = h.get(i);
            if (m.role() != Message.Role.USER || m.isObservation()) continue;
            if (!m.text().startsWith("[harness-j ")) return i;
        }
        return -1;
    }

    /**
     * 注入不消耗轮次名额：有注入与无注入时，保护区起点必须相同。
     *
     * <p>注意保护区是 {@code [start, size)}，尾部注入<b>物理上</b>仍在区间内（它就在最后），
     * 这没问题——要防的是它被 {@code protectStartByTurns} <b>计为一个轮次</b>，
     * 从而把 k 个真人轮的名额用掉、让起点前移失败。
     */
    @Test
    void engineInjections_doNotConsumeTurnQuota() {
        List<Message> clean = history(0, true);
        List<Message> dirty = history(2, true);
        int sClean = Compactor.protectStartByTurns(clean, 2);
        int sDirty = Compactor.protectStartByTurns(dirty, 2);
        assertEquals(sClean, sDirty, "尾部 2 条引擎注入改变了保护区起点 ⇒ 它们被算成了真人轮");

        int humans = 0;
        for (int i = sDirty; i < dirty.size(); i++) {
            if (dirty.get(i).isHumanTurn()) humans++;
        }
        assertEquals(2, humans, "窗口内的真人轮数必须正好等于 protectLastTurns（注入一条都不算）");
    }

    @Test
    void recentHumanTurn_staysInTail_evenWithTrailingInjections() {
        double ratio = TokenRatioEstimator.coldStart().ratio();
        // tokenBudget 故意给小，逼出"轮数兜底"这条路径（注入挤名额正是在这里显形）
        for (int k : new int[]{1, 2, 3}) {
            List<Message> clean = history(0, true);
            List<Message> dirty = history(2, true);
            int sClean = SummaryCompactor.Llm.resolveTailStart(clean, ratio, 300, 1_000_000, k);
            int sDirty = SummaryCompactor.Llm.resolveTailStart(dirty, ratio, 300, 1_000_000, k);
            int lastHuman = lastHumanIdx(dirty);

            assertTrue(lastHuman >= sDirty,
                    "protectLastTurns=" + k + "：尾部注入 2 条后，最近一轮真人提问(idx " + lastHuman
                            + ")被划入 head 会被摘要(tailStart=" + sDirty + ")，无注入时 tailStart=" + sClean);
        }
    }

    /**
     * 同一批注入文本，三种承载方式的边界对比 —— 证明 origin 就是致因，且本测试有牙。
     * <ul>
     *   <li>无注入：基线；</li>
     *   <li>作为工具输出（observation）：不是轮，边界不动；</li>
     *   <li>作为<b>引擎注入且已标注</b>：不是真人轮，边界不动（＝修复后的正确行为）；</li>
     *   <li>作为<b>未标注/HUMAN 的 USER 消息</b>（＝修复前的旧语义）：被算成真人轮，
     *       边界后移、最近一轮真人提问被挤出 tail。这条就是"缺陷复现"，缺了它上面三条
     *       即使判据写错也能一起通过。</li>
     * </ul>
     */
    @Test
    void boundary_movesOnlyWhenInjectionLacksEngineOrigin() {
        double ratio = TokenRatioEstimator.coldStart().ratio();
        int base = SummaryCompactor.Llm.resolveTailStart(history(0, true), ratio, 300, 1_000_000, 2);
        int asObs = SummaryCompactor.Llm.resolveTailStart(history(2, false), ratio, 300, 1_000_000, 2);
        int asEngine = SummaryCompactor.Llm.resolveTailStart(history(2, true), ratio, 300, 1_000_000, 2);
        int asLegacy = SummaryCompactor.Llm.resolveTailStart(historyLegacyLabeled(2), ratio, 300, 1_000_000, 2);

        assertEquals(base, asObs, "同文本作为工具输出时不该改变 tail 边界");
        assertEquals(base, asEngine,
                "已标注 ENGINE 的注入不该改变 tail 边界——这正是本次修复的效果");
        assertTrue(asLegacy > base,
                "未标注（旧语义）的同样文本必须把边界往后推（真人轮被挤出）——否则本测试没有牙");
        int realHuman = lastRealHumanIdx(historyLegacyLabeled(2));
        assertTrue(realHuman < asLegacy,
                "旧语义下最近一轮真人提问(idx " + realHuman + ")确实落进 head 会被摘要(tailStart=" + asLegacy + ")");
        List<Message> fixed = history(2, true);
        assertTrue(lastRealHumanIdx(fixed) >= SummaryCompactor.Llm.resolveTailStart(fixed, ratio, 300, 1_000_000, 2),
                "修复后同一条真人提问必须留在 tail 保护区");
    }

    /** 与 {@code history(n,true)} 同结构，但注入按<b>修复前</b>的形态落库（普通 USER 消息，无 ENGINE 标注）。 */
    private static List<Message> historyLegacyLabeled(int inj) {
        List<Message> h = history(0, true);
        for (int i = 0; i < inj; i++) {
            h.add(Message.user("legacy" + i, "[harness-j 防死循环提醒] 注入" + i + " " + "w".repeat(60)));
        }
        return h;
    }

    @Test
    void legacyUnlabeledMessage_stillCountsAsHumanTurn_zeroBehaviorDrift() {
        // 旧库行没有 origin：必须仍按真人轮算，否则本次改动会让历史会话的压缩视图整体位移
        Message legacy = new Message("l1", Message.Role.USER, null,
                List.of(new Part.Text("旧库里的真人提问", false)), null, null, false, 1);
        assertFalse(legacy.isEngineAuthored(), "未标注不得被判成引擎注入");
        assertTrue(legacy.isHumanTurn());
    }
}
