package dev.harnessj.context;

import dev.harnessj.llm.HistoryFlattener;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.Part;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 视图整形：token 比例水位（含下限）+ 按轮保护区。掩码对象是<b> observation USER 消息文本</b>
 * （工具输出进 body 的唯一载体）；assistant 侧 ToolState.Completed.output 副本不被改动（它根本不回放）。
 * 远期 observation 整段掩码（保留长度）、保护区超 cap 掐头去尾。入参为规范化视图。
 */
class CompactorTest {

    private static Message userN(String id, int len) {
        return Message.user(id, "x".repeat(len));
    }

    /** 真实引擎布局：assistant 带 ToolCallPart + 独立 observation 消息，二者各持一份输出。 */
    private static List<Message> toolTurn(String aid, String oid, String callId, int outLen) {
        String out = "y".repeat(outLen);
        Part.ToolCallPart tc = new Part.ToolCallPart(callId, "read", "{}",
                new Part.ToolState.Completed(1L, null, out));
        Message a = new Message(aid, Message.Role.ASSISTANT, null, List.of(tc), null,
                Message.FINISH_TOOL_CALLS, false, 1);
        return List.of(a, Message.observation(oid, callId, out));
    }

    private static List<Message> concat(List<Message>... groups) {
        List<Message> out = new ArrayList<>();
        for (List<Message> g : groups) out.addAll(g);
        return out;
    }

    private static String obsText(List<Message> msgs, String oid) {
        for (Message m : msgs) if (m.id().equals(oid)) return m.text();
        throw new AssertionError("missing observation " + oid);
    }

    private static String toolStateOutput(List<Message> msgs, String aid) {
        for (Message m : msgs) {
            if (m.id().equals(aid)) {
                Part.ToolCallPart tc = (Part.ToolCallPart) m.parts().get(0);
                return ((Part.ToolState.Completed) tc.state()).output();
            }
        }
        throw new AssertionError("missing assistant " + aid);
    }

    @Test
    void 未超水位原样返回同一引用() {
        List<Message> all = concat(List.of(Message.system("s", "sys"), userN("0", 50)),
                toolTurn("a", "o", "c1", 80));
        List<Message> norm = HistoryFlattener.normalize(all);
        List<Message> out = new Compactor().compact(norm, 1.0, 10_000, 2);
        assertSame(norm, out, "未超水位不做副本");
    }

    @Test
    void 超水位后整段掩码远期observation而非tool_state副本() {
        // 两轮：[u0, a0, o0(500)] [u1, a1, o1(500)]，保护 1 轮 → 远期 o0 整段掩码、o1 保留。
        List<Message> all = concat(List.of(userN("u0", 10)), toolTurn("a0", "o0", "c0", 500),
                List.of(userN("u1", 10)), toolTurn("a1", "o1", "c1", 500));
        List<Message> norm = HistoryFlattener.normalize(all);
        int tokens = Compactor.estimateTokens(norm, 1.0);
        List<Message> out = new Compactor().compact(norm, 1.0, tokens - 100, 1);
        assertNotSame(norm, out);
        String old = obsText(out, "o0");
        assertTrue(old.length() < 500 && old.contains("原始长度"), "远期 observation 应被整段掩码: " + old);
        assertEquals(500, obsText(out, "o1").length(), "保护区 observation 不整段掩码");
        // 关键回归：assistant 侧 tool state 副本不被改动（它不进 body，改它无意义）。
        assertEquals(500, toolStateOutput(out, "a0").length(), "tool state 副本应保持原样");
    }

    @Test
    void 掩码后水位估算真实下降_不再永久超水位空转() {
        List<Message> all = concat(List.of(userN("u0", 10)), toolTurn("a0", "o0", "c0", 500),
                List.of(userN("u1", 10)), toolTurn("a1", "o1", "c1", 500));
        List<Message> norm = HistoryFlattener.normalize(all);
        int wm = Compactor.estimateTokens(norm, 1.0) - 100;
        List<Message> out = new Compactor().compact(norm, 1.0, wm, 1);
        assertTrue(Compactor.estimateTokens(out, 1.0) < wm,
                "掩码 observation 后估算应降到水位下（旧实现改 tool state 副本导致估算不降、永久空转）");
    }

    @Test
    void 保护区超cap的长observation掐头去尾() {
        List<Message> all = concat(List.of(userN("u0", 10)), toolTurn("a0", "o0", "c0", 4000));
        List<Message> norm = HistoryFlattener.normalize(all);
        int tokens = Compactor.estimateTokens(norm, 1.0);
        List<Message> out = new Compactor().compact(norm, 1.0, tokens - 100, 1);
        String o = obsText(out, "o0");
        assertTrue(o.contains("掐头去尾"), "保护区超长应掐头去尾: " + o.substring(0, Math.min(60, o.length())));
        assertTrue(o.length() < 4000 && o.length() >= 1000, "头500+尾500+占位: len=" + o.length());
    }

    @Test
    void 按轮保护而非固定条数() {
        // 一轮含 6 个工具输出（12 条消息）；下一轮 user 起于 index 13。保护最近 1 轮 → 前面全为远期。
        List<Message> big = new ArrayList<>();
        big.add(userN("u0", 10));
        for (int i = 0; i < 6; i++) big.addAll(toolTurn("a" + i, "o" + i, "c" + i, 400));
        big.add(userN("u1", 10));
        big.addAll(toolTurn("aX", "oX", "cX", 400));
        List<Message> norm = HistoryFlattener.normalize(big);
        int ps = Compactor.protectStartByTurns(norm, 1);
        assertEquals(13, ps);
        int tokens = Compactor.estimateTokens(norm, 1.0);
        List<Message> out = new Compactor().compact(norm, 1.0, tokens - 50, 1);
        assertTrue(obsText(out, "o0").contains("原始长度"), "远期 observation 掩码");
        assertEquals(400, obsText(out, "oX").length(), "最近一轮 observation 不整段掩码");
    }

    @Test
    void 无user轮则全保护不掩码() {
        List<Message> all = concat(toolTurn("a0", "o0", "c0", 5000));
        List<Message> norm = HistoryFlattener.normalize(all);
        assertEquals(norm.size(), Compactor.protectStartByTurns(norm, 2));
    }

    @Test
    void 短observation低于掩码阈值不动() {
        List<Message> all = concat(List.of(userN("u0", 10)), toolTurn("a0", "o0", "c0", 100),
                List.of(userN("u1", 10)), toolTurn("a1", "o1", "c1", 100));
        List<Message> norm = HistoryFlattener.normalize(all);
        int tokens = Compactor.estimateTokens(norm, 1.0);
        List<Message> out = new Compactor().compact(norm, 1.0, tokens - 100, 1);
        assertEquals(100, obsText(out, "o0").length(), "远期短输出(≤200)不该被掩码");
    }

    @Test
    void 已prune的observation占位符不被二次处理() {
        // prune 命中的 observation 在规范化视图里已是短占位符，视图轨不应再动它。
        String big = "y".repeat(5000);
        Part.ToolCallPart tc = new Part.ToolCallPart("c0", "read", "{}",
                new Part.ToolState.Completed(1L, 99L, big));
        Message a = new Message("a0", Message.Role.ASSISTANT, null, List.of(tc), null,
                Message.FINISH_TOOL_CALLS, false, 1);
        List<Message> all = concat(List.of(userN("u0", 10)), List.of(a, Message.observation("o0", "c0", big)),
                List.of(userN("u1", 10)), toolTurn("a1", "o1", "c1", 500));
        List<Message> norm = HistoryFlattener.normalize(all);
        assertEquals(HistoryFlattener.PRUNED, obsText(norm, "o0"), "prune 占位符");
        int tokens = Compactor.estimateTokens(norm, 1.0);
        List<Message> out = new Compactor().compact(norm, 1.0, Math.max(1, tokens - 100), 1);
        assertEquals(HistoryFlattener.PRUNED, obsText(out, "o0"), "占位符不被二次掩码");
    }
}