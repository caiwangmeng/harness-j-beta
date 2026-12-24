package dev.harnessj.schema;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * origin（谁写的）与 synthetic（能否剔除）必须正交 —— 这是"引擎注入可辨识"的数据层地基。
 *
 * <p>历史病灶：{@code Message.text()} 只认 synthetic，于是"这段是引擎写的"在落库那一刻就被丢弃，
 * 模型把引擎文案当工具输出复述、下一轮自我坐实成"检测到注入"。见
 * 引擎注入治理-评审与定级-20261219.md §1。
 */
class PartOriginTest {

    @Test
    void twoArgConstructorStaysUnlabeled_soLegacyBehaviorUnchanged() {
        Part.Text t = new Part.Text("x", false);
        assertNull(t.origin(), "2 参构造必须留 null（未标注），否则旧库/旧调用点语义被悄悄改写");
        assertFalse(t.fromEngine());
    }

    @Test
    void engineUser_isSentToModel_butNotCountedAsHumanTurn() {
        Message m = Message.engineUser("i1", "[harness-j 防死循环提醒] 别再重试");
        assertFalse(m.parts().stream().map(Part.Text.class::cast).findFirst().orElseThrow().synthetic(),
                "注入必须 synthetic=false：置 true 会被 text() 剔除，防呆提醒静默失效");
        assertTrue(m.isEngineAuthored());
        assertFalse(m.isHumanTurn(), "引擎注入不得占「真人轮」名额（否则把真人提问挤进摘要区）");
        assertTrue(m.text().contains("防死循环提醒"), "但内容仍要正常渲染给模型");
    }

    @Test
    void humanTurn_andObservation_areDistinguishable() {
        assertTrue(Message.user("u1", "真人提问").isHumanTurn());
        Message obs = Message.observation("o1", "call-1", "工具输出");
        assertFalse(obs.isHumanTurn(), "observation 不是轮");
        assertEquals(Part.Origin.TOOL, ((Part.Text) obs.parts().get(0)).origin());
    }

    @Test
    void observationWithEngineHint_splitsIntoTwoDiscriminableParts() {
        Message m = Message.observation("o1", "c1", "ERR_BASH_EXIT: exit=1", "修正参数后重试");
        assertEquals(2, m.parts().size(), "工具原文与引擎文案必须分列，而非拼成一串");
        Part.Text raw = (Part.Text) m.parts().get(0);
        Part.Text hint = (Part.Text) m.parts().get(1);
        assertEquals(Part.Origin.TOOL, raw.origin());
        assertEquals(Part.Origin.ENGINE, hint.origin());
        assertEquals("ERR_BASH_EXIT: exit=1", raw.text(), "工具原文必须字节级原样，才谈得上不可信数据隔离");
        // text() 仍是两者拼接（发给模型的内容不变），但来源可判别
        assertTrue(m.text().contains("ERR_BASH_EXIT") && m.text().contains("修正参数"));
    }

    @Test
    void observationWithoutHint_degradesToSinglePart() {
        Message m = Message.observation("o1", "c1", "out", null);
        assertEquals(1, m.parts().size());
        assertEquals(Message.observation("o1", "c1", "out").parts().size(), m.parts().size(),
                "hint 为空必须与旧的单参工厂逐字节等价");
    }

    @Test
    void engineObservation_keepsToolCallId_forPairingButLabeledEngine() {
        Message m = Message.engineObservation("o1", "c1", "操作被拦截 (ERR_DOOM_LOOP): …");
        assertEquals("c1", m.toolCallId(), "tool_use↔tool_result 成对是 API 硬约束，不能因为打标就丢配对");
        assertTrue(m.isObservation());
        assertTrue(m.isEngineAuthored(), "拦停文本是引擎造的，不得谎报为工具输出");
    }

    @Test
    void mixedParts_withHumanText_areNotEngineAuthored() {
        // 保守判据：掺了真人文本就按真人轮算（宁可等价于旧行为，也不要误剔真人轮）
        Message m = new Message("x", Message.Role.USER, null,
                List.of(Part.Text.engine("引擎话"), new Part.Text("真人话", false, Part.Origin.HUMAN)),
                null, null, false, 1);
        assertFalse(m.isEngineAuthored());
        assertTrue(m.isHumanTurn());
    }

    /**
     * 渲染轨真值表（九组）。这张表是<b>前后端唯一的对齐契约</b>：前端
     * {@code js/history.js#isEngineInject} 决定"这条 USER 消息要不要开一个新的 .wrap.turn"，
     * 后端 {@code isRenderTurn()} 决定"这条消息要不要算一轮（总数/索引行/页内计数）"。
     * 两侧错开任意一格，就会出现"索引有行、DOM 无宿主"的点不到的死条目，
     * 或者「共 17 轮 / 已加载 18 轮」两个总数打架（实测 web-1797933187331）。
     * 九组均已用 CDP 在真实页面里与前端逐格比对通过（见 20261223_轮次口径与翻页成本-待决策.md）。
     */
    @Test
    void renderTurn_truthTable_matchesFrontendIsEngineInject() {
        // 1) 真人提问 → 算一轮
        assertTrue(Message.user("u", "问题").isRenderTurn());
        // 2) 整段 ENGINE（doom-loop 防死循环提醒 / 压缩续跑提示）→ 不算
        assertFalse(new Message("e", Message.Role.USER, null,
                List.of(new Part.Text("提醒", false, Part.Origin.ENGINE)), null, null, false, 1).isRenderTurn());
        // 3) 整段 SUBAGENT（子智能体报告）→ 不算（与 ENGINE 同等，漏它就又分家）
        assertFalse(new Message("s", Message.Role.USER, null,
                List.of(new Part.Text("报告", false, Part.Origin.SUBAGENT)), null, null, false, 1).isRenderTurn());
        // 4) 老库 marker：只有 synthetic、origin 缺省 → 不算（isHumanTurn 会算，渲染轨必须更严）
        Message legacy = new Message("l", Message.Role.USER, null,
                List.of(new Part.Text("What did we do so far?", true)), null, null, false, 1);
        assertTrue(legacy.isHumanTurn(), "压缩轨不看 synthetic —— 所以轮次计数不能拿 isHumanTurn 当判据");
        assertFalse(legacy.isRenderTurn());
        // 5/6/7) 掺有任一人写/工具写文本段就仍是真人轮（every 语义，与前端 tp.every(...) 同构）
        assertTrue(row(Part.Origin.HUMAN, false, Part.Origin.ENGINE, false).isRenderTurn());
        assertTrue(row(null, true, Part.Origin.HUMAN, false).isRenderTurn());
        assertTrue(row(Part.Origin.SUBAGENT, false, Part.Origin.HUMAN, false).isRenderTurn());
        // 8) 没有任何 text part（只有压缩任务标记）→ 维持旧行为算一轮，不因数据形状意外吞轮
        assertTrue(new Message("n", Message.Role.USER, null,
                List.of(new Part.CompactionTask(true, false, false, null)), null, null, false, 1).isRenderTurn());
        // 9) observation 永远不算轮（工具回传），即使带 HUMAN origin
        assertFalse(Message.observation("o", "call_1", "输出").isRenderTurn());
    }

    private static Message row(Part.Origin o1, boolean syn1, Part.Origin o2, boolean syn2) {
        return new Message("r", Message.Role.USER, null,
                List.of(new Part.Text("a", syn1, o1), new Part.Text("b", syn2, o2)), null, null, false, 1);
    }

    @Test
    void compactionMarker_isEngineEvenThoughSynthetic() {
        // 压缩 marker：synthetic=true 且由引擎写。isEngineAuthored 刻意不看 synthetic，
        // 否则 marker 会被漏判成"真人轮"，而它只在压缩时出现——正是最需要它不算一轮的时刻。
        Message marker = new Message("k", Message.Role.USER, null,
                List.of(new Part.Text("（上下文已压缩）", true, Part.Origin.ENGINE),
                        new Part.CompactionTask(true, false, false, null)),
                null, null, false, 1);
        assertTrue(marker.isEngineAuthored());
        assertFalse(marker.isHumanTurn());
    }
}
