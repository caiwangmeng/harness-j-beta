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
