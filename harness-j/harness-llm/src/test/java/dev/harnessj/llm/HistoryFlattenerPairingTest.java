package dev.harnessj.llm;

import dev.harnessj.schema.Message;
import dev.harnessj.schema.Part;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * F3 配对硬约束的护栏：tool_use ↔ tool_result <b>必须成对、且按调用顺序连续</b>。
 *
 * <p>与 {@link HistoryFlattenerTest} 分开写：那份覆盖的是"非终态 → 合成中断"这一条既有路径，
 * 而本文件钉的是它<b>没覆盖</b>的两类破洞——
 * <ol>
 *   <li>state 已是终态（Completed/Failed）但 observation 行缺失（崩溃/被 kill 落在
 *       {@code replaceMessage} 与 {@code appendMessage} 两次独立提交之间）；</li>
 *   <li>批次部分完成时，合成结果插在真实结果之前 → tool 结果顺序与 tool_calls 声明顺序错位。</li>
 * </ol>
 * 这两类都会让 provider 直接 400（Anthropic: tool_use ids without tool_result；
 * OpenAI 兼容端: tool_call_ids did not have response messages）。
 */
class HistoryFlattenerPairingTest {

    private static Message assistantWith(long at, Part.ToolCallPart... calls) {
        return assistantWith("a1", at, calls);
    }

    private static Message assistantWith(String id, long at, Part.ToolCallPart... calls) {
        return new Message(id, Message.Role.ASSISTANT, null, List.of(calls), null,
                Message.FINISH_TOOL_CALLS, false, at);
    }

    private static Part.ToolCallPart call(String id, String name, Part.ToolState state) {
        return new Part.ToolCallPart(id, name, "{\"command\":\"echo " + name + "\"}", state);
    }

    /** 断言：body 里每个 tool_use 的 callId 都有且仅有一个 tool 结果，且结果顺序 = 调用声明顺序。 */
    private static void assertPaired(List<Message> body) {
        List<String> declared = new ArrayList<>();
        List<String> answered = new ArrayList<>();
        for (Message m : body) {
            if (m.role() == Message.Role.ASSISTANT) {
                for (Part.ToolCallPart tc : m.toolCalls()) declared.add(tc.callId());
            }
            if (m.isObservation()) answered.add(m.toolCallId());
        }
        assertEquals(declared.size(), answered.size(),
                "tool_use 数(" + declared.size() + ") 与 tool_result 数(" + answered.size() + ") 不等 → provider 400");
        assertEquals(declared, answered, "tool 结果顺序与 tool_calls 声明顺序错位 → provider 400");
    }

    /**
     * 破洞①：Completed 但 observation 行丢了（618 与 625 之间被 kill）。
     * 旧实现判据是「state 不是 Completed 才补」→ 这里一个都不补 → 悬空 tool_use。
     */
    @Test
    void terminalStateWithoutObservationIsStillRepaired() {
        Message a = assistantWith(1L,
                call("c1", "bash", new Part.ToolState.Completed(1L, null, "638 style.css")));
        var out = HistoryFlattener.normalize(List.of(a, Message.user("u1", "继续")));
        assertPaired(out);
        // 补出来的内容必须是真实输出，而不是 "interrupted" 占位——数据就在 state.output 里。
        String result = out.stream().filter(Message::isObservation).findFirst().orElseThrow().text();
        assertTrue(result.contains("638 style.css"), "应回填 state.output 的真实内容，实得: " + result);
    }

    /** 破洞①的 Failed 变体：error 文本内联在 state.error，同样不许悬空。 */
    @Test
    void failedStateWithoutObservationUsesErrorText() {
        Message a = assistantWith(1L,
                call("c1", "bash", new Part.ToolState.Failed(1L, "boom: exit=1", false)));
        var out = HistoryFlattener.normalize(List.of(a));
        assertPaired(out);
        assertTrue(out.stream().filter(Message::isObservation).findFirst().orElseThrow().text()
                .contains("boom: exit=1"));
    }

    /**
     * 破洞②：批次里第一条已完成（真实 observation 在库中排在后），第二三条被中断（无 observation）。
     * 旧实现把合成结果统一 append 在 assistant 之后 → 顺序变成 [合成c2, 合成c3, 真实c1]，与声明顺序错位。
     */
    @Test
    void partialBatchKeepsResultOrderAlignedWithCallOrder() {
        Message a = assistantWith(1L,
                call("c1", "bash", new Part.ToolState.Completed(1L, null, "out1")),
                call("c2", "bash", new Part.ToolState.Running(2L)),
                call("c3", "bash", new Part.ToolState.Running(3L)));
        // 真实库序：assistant → ... → obs(c1)。注意 obs(c1) 在 assistant 之后但排在合成位之后。
        var out = HistoryFlattener.normalize(List.of(a, Message.observation("o1", "c1", "out1"),
                Message.user("u2", "继续")));
        assertPaired(out);
        List<String> answered = new ArrayList<>();
        for (Message m : out) if (m.isObservation()) answered.add(m.toolCallId());
        assertEquals(List.of("c1", "c2", "c3"), answered);
        assertEquals("out1", out.stream().filter(Message::isObservation).findFirst().orElseThrow().text());
    }

    /** 已配对的正常批次不得被改动（零回归面）。 */
    @Test
    void fullyPairedBatchPassesThroughUnchanged() {
        Message a = assistantWith(1L,
                call("c1", "bash", new Part.ToolState.Completed(1L, null, "r1")),
                call("c2", "read_file", new Part.ToolState.Completed(2L, null, "r2")));
        var out = HistoryFlattener.normalize(List.of(a,
                Message.observation("o1", "c1", "r1"), Message.observation("o2", "c2", "r2"),
                Message.user("u1", "下一步")));
        assertPaired(out);
        assertEquals(4, out.size(), "成对历史不应增删消息");
        assertFalse(out.stream().filter(Message::isObservation)
                .anyMatch(m -> m.text().contains("interrupted")));
    }

    /** prune 过的成对批次：占位符仍要对位，且不得新增消息。 */
    @Test
    void prunedPairingKeepsSlotAndOrder() {
        Message a = assistantWith(1L,
                call("c1", "bash", new Part.ToolState.Completed(1L, 9L, "huge")),
                call("c2", "bash", new Part.ToolState.Completed(2L, null, "small")));
        var out = HistoryFlattener.normalize(List.of(a,
                Message.observation("o1", "c1", "huge"), Message.observation("o2", "c2", "small")));
        assertPaired(out);
        List<String> texts = new ArrayList<>();
        out.stream().filter(Message::isObservation).forEach(m -> texts.add(m.text()));
        assertEquals(List.of(HistoryFlattener.PRUNED, "small"), texts);
    }

    /**
     * 中断补洞必须用<b>稳定 id</b>：每轮请求都重新 normalize，若 id 由 {@code Ids.next()} 现生成，
     * 同一个 tool_result 在两次请求里 id 不同 → 落库审计/快照 diff/前缀缓存全部对不上。
     */
    @Test
    void synthesizedObservationIdIsStableAcrossCalls() {
        Message a = assistantWith(1L, call("c1", "bash", new Part.ToolState.Running(2L)));
        List<Message> h = List.of(a);
        var first = HistoryFlattener.normalize(h);
        var second = HistoryFlattener.normalize(h);
        String id1 = first.stream().filter(Message::isObservation).findFirst().orElseThrow().id();
        String id2 = second.stream().filter(Message::isObservation).findFirst().orElseThrow().id();
        assertEquals(id1, id2, "合成 observation 的 id 必须可重现");
        assertTrue(id1.contains("c1"), "id 应由 callId 派生，实得: " + id1);
    }

    /** 多轮历史里多处破洞要一次全补上（不是一轮只补一个）。 */
    @Test
    void repairsEveryBreakInLongerHistory() {
        Message a1 = assistantWith(1L,
                call("c1", "bash", new Part.ToolState.Completed(1L, null, "r1")));
        Message a2 = assistantWith(2L,
                call("c2", "bash", new Part.ToolState.Failed(2L, "err2", true, 9L)),
                call("c3", "grep", new Part.ToolState.Pending()));
        var out = HistoryFlattener.normalize(List.of(
                Message.user("u0", "开工"), a1, a2, Message.user("u1", "继续")));
        assertPaired(out);
        List<String> answered = new ArrayList<>();
        for (Message m : out) if (m.isObservation()) answered.add(m.toolCallId());
        assertEquals(List.of("c1", "c2", "c3"), answered);
    }

    /** 终态但 output/error 都是空串：必须退化成中断占位，不能回填空文本（Anthropic 拒绝空 content）。 */
    @Test
    void emptyTerminalOutputFallsBackToPlaceholder() {
        Message a = assistantWith(1L,
                call("c1", "bash", new Part.ToolState.Completed(1L, null, "")));
        var out = HistoryFlattener.normalize(List.of(a));
        assertPaired(out);
        String text = out.stream().filter(Message::isObservation).findFirst().orElseThrow().text();
        assertFalse(text.isEmpty(), "不得回填空 observation");
    }

    /**
     * 幂等：{@code buildHistory} 已经 normalize 过一次，两个 Provider 内部还会再跑一次
     * （AnthropicClient / OpenAICompatClient）。第二次必须是<b>纯 no-op</b>——否则每发一次请求
     * 结果就被重排一遍，计量与真实 body 也会漂移。
     */
    @Test
    void secondPassIsANoOpOnBrokenHistory() {
        Message a = assistantWith(1L,
                call("c1", "bash", new Part.ToolState.Completed(1L, null, "out1")),
                call("c2", "bash", new Part.ToolState.Running(2L)),
                call("c3", "grep", new Part.ToolState.Pending()));
        List<Message> once = HistoryFlattener.normalize(List.of(
                Message.user("u0", "开工"), a, Message.observation("o1", "c1", "out1"),
                Message.user("u1", "继续")));
        List<Message> twice = HistoryFlattener.normalize(once);
        assertEquals(ids(once), ids(twice), "二次规范化改变了消息序列 → 不幂等");
        assertEquals(texts(once), texts(twice), "二次规范化改变了内容");
        // 且对非终态 part 的重写也要稳定：c2/c3 在第二次必须仍是 Failed(interrupted)
        for (Message m : twice) {
            for (Part.ToolCallPart tc : m.toolCalls()) {
                if (tc.callId().equals("c2") || tc.callId().equals("c3")) {
                    assertTrue(tc.state() instanceof Part.ToolState.Failed, tc.callId() + " 应已标为 Failed");
                }
            }
        }
    }

    /** 重复结果（同一 callId 两条 observation）只留首条——多条 tool_result 同样会让 provider 400。 */
    @Test
    void duplicateObservationsCollapseToOne() {
        Message a = assistantWith(1L, call("c1", "bash", new Part.ToolState.Completed(1L, null, "r1")));
        var out = HistoryFlattener.normalize(List.of(a,
                Message.observation("o1", "c1", "r1"), Message.observation("o2", "c1", "r1-again")));
        assertPaired(out);
        assertEquals(1, out.stream().filter(Message::isObservation).count());
    }

    /** 结果行排在 assistant <b>之前</b>（压缩残骸/历史导入）不得被丢，且必须挪到 assistant <b>之后</b>。 */
    @Test
    void observationAheadOfItsAssistantIsMovedAfterIt() {
        Message a = assistantWith(2L, call("c1", "bash", new Part.ToolState.Completed(1L, null, "r1")));
        var out = HistoryFlattener.normalize(List.of(Message.observation("o1", "c1", "r1"), a));
        assertPaired(out);
        assertEquals("r1", out.stream().filter(Message::isObservation).findFirst().orElseThrow().text());
        int ai = -1, oi = -1;
        for (int i = 0; i < out.size(); i++) {
            if (out.get(i).role() == Message.Role.ASSISTANT && ai < 0) ai = i;
            if (out.get(i).isObservation() && oi < 0) oi = i;
        }
        assertTrue(oi > ai, "tool_result 排在 tool_use 之前 → provider 报 tool_result without tool_use（ai="
                + ai + " oi=" + oi + "）");
    }

    /**
     * 同一 callId 在两条 assistant 里重复出现（重放残留/手工导入）：provider 会看到两个同 id 的
     * tool_use 却只有一个结果 → 只保留首个声明，否则同样 400。
     */
    @Test
    void duplicateToolUseAcrossMessagesIsDeduped() {
        Message a1 = assistantWith(1L, call("c1", "bash", new Part.ToolState.Completed(1L, null, "r1")));
        Message a2 = assistantWith(2L, call("c1", "bash", new Part.ToolState.Completed(1L, null, "r1")));
        var out = HistoryFlattener.normalize(List.of(a1, Message.observation("o1", "c1", "r1"), a2));
        assertPaired(out);
        List<String> declared = new ArrayList<>();
        for (Message m : out) for (Part.ToolCallPart tc : m.toolCalls()) declared.add(tc.callId());
        assertEquals(List.of("c1"), declared, "重复的 tool_use 必须只留首个");
    }

    private static List<String> ids(List<Message> ms) {
        List<String> r = new ArrayList<>();
        for (Message m : ms) r.add(m.id());
        return r;
    }

    private static List<String> texts(List<Message> ms) {
        List<String> r = new ArrayList<>();
        for (Message m : ms) r.add(m.role() + "|" + m.text());
        return r;
    }
}
