package dev.harnessj.context;

import dev.harnessj.common.ContextDefaults;
import dev.harnessj.common.prompts.ContextPrompts;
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
 * 远期 observation 超掩码阈值整段掩码（保留长度），保护区超掐头阈值(cap)才掐头去尾。入参为规范化视图。
 *
 * <p>样本长度一律由 {@link ContextDefaults} 常量派生，阈值调整时测试自动跟随，不再硬编码临界值。
 */
class CompactorTest {

    /** 落在 (远期掩码阈值, 保护区 cap) 之间：远期应整段掩码，保护区应原样保留（cap 须 ≥ 掩码阈值）。 */
    private static final int FAR_ONLY = ContextDefaults.DEF_TOOL_RESULT_MASK_THRESHOLD + 1000;
    /** 超过保护区 cap：远期整段掩码，保护区掐头去尾为 头(HEAD)+尾(TAIL)+占位。 */
    private static final int OVER_CAP = ContextDefaults.DEF_PROTECT_TOOLCAP + 1000;
    /** 低于任一阈值的短输出：不掩码、不裁剪。 */
    private static final int SHORT = 100;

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
        // 两轮：[u0, a0, o0(FAR_ONLY)] [u1, a1, o1(FAR_ONLY)]，保护 1 轮 → 远期 o0 整段掩码、o1 原样保留。
        List<Message> all = concat(List.of(userN("u0", 10)), toolTurn("a0", "o0", "c0", FAR_ONLY),
                List.of(userN("u1", 10)), toolTurn("a1", "o1", "c1", FAR_ONLY));
        List<Message> norm = HistoryFlattener.normalize(all);
        int tokens = Compactor.estimateTokens(norm, 1.0);
        List<Message> out = new Compactor().compact(norm, 1.0, tokens - 100, 1);
        assertNotSame(norm, out);
        String old = obsText(out, "o0");
        assertTrue(old.length() < FAR_ONLY && old.contains("原始长度"), "远期 observation 应被整段掩码: " + old);
        // FAR_ONLY 落在 [掩码阈值, cap) 内：保护区既不整段掩码也不掐头去尾，原样保留。
        assertEquals(FAR_ONLY, obsText(out, "o1").length(), "保护区 observation 未超 cap 应保持原样");
        // 关键回归：assistant 侧 tool state 副本不被改动（它不进 body，改它无意义）。
        assertEquals(FAR_ONLY, toolStateOutput(out, "a0").length(), "tool state 副本应保持原样");
    }

    @Test
    void 掩码后水位估算真实下降_不再永久超水位空转() {
        List<Message> all = concat(List.of(userN("u0", 10)), toolTurn("a0", "o0", "c0", FAR_ONLY),
                List.of(userN("u1", 10)), toolTurn("a1", "o1", "c1", FAR_ONLY));
        List<Message> norm = HistoryFlattener.normalize(all);
        int wm = Compactor.estimateTokens(norm, 1.0) - 100;
        List<Message> out = new Compactor().compact(norm, 1.0, wm, 1);
        assertTrue(Compactor.estimateTokens(out, 1.0) < wm,
                "掩码 observation 后估算应降到水位下（旧实现改 tool state 副本导致估算不降、永久空转）");
    }

    @Test
    void 保护区超cap的长observation掐头去尾() {
        List<Message> all = concat(List.of(userN("u0", 10)), toolTurn("a0", "o0", "c0", OVER_CAP));
        List<Message> norm = HistoryFlattener.normalize(all);
        int tokens = Compactor.estimateTokens(norm, 1.0);
        List<Message> out = new Compactor().compact(norm, 1.0, tokens - 100, 1);
        String o = obsText(out, "o0");
        assertTrue(o.contains("掐头去尾"), "保护区超 cap 应掐头去尾: " + o.substring(0, Math.min(60, o.length())));
        int expected = ContextDefaults.DEF_MASK_HEAD + ContextDefaults.DEF_MASK_TAIL
                + ContextPrompts.HEAD_TAIL_MARK.length();
        assertEquals(expected, o.length(), "头HEAD+尾TAIL+占位: len=" + o.length());
    }

    @Test
    void 按轮保护而非固定条数() {
        // 一轮含 6 个工具输出（12 条消息）；下一轮 user 起于 index 13。保护最近 1 轮 → 前面全为远期。
        List<Message> big = new ArrayList<>();
        big.add(userN("u0", 10));
        for (int i = 0; i < 6; i++) big.addAll(toolTurn("a" + i, "o" + i, "c" + i, FAR_ONLY));
        big.add(userN("u1", 10));
        big.addAll(toolTurn("aX", "oX", "cX", FAR_ONLY));
        List<Message> norm = HistoryFlattener.normalize(big);
        int ps = Compactor.protectStartByTurns(norm, 1);
        assertEquals(13, ps);
        int tokens = Compactor.estimateTokens(norm, 1.0);
        List<Message> out = new Compactor().compact(norm, 1.0, tokens - 50, 1);
        assertTrue(obsText(out, "o0").contains("原始长度"), "远期 observation 掩码");
        assertEquals(FAR_ONLY, obsText(out, "oX").length(), "最近一轮未超 cap 不整段掩码");
    }

    @Test
    void 无user轮则全保护不掩码() {
        List<Message> all = concat(toolTurn("a0", "o0", "c0", OVER_CAP));
        List<Message> norm = HistoryFlattener.normalize(all);
        assertEquals(norm.size(), Compactor.protectStartByTurns(norm, 2));
    }

    @Test
    void 短observation低于掩码阈值不动() {
        List<Message> all = concat(List.of(userN("u0", 10)), toolTurn("a0", "o0", "c0", SHORT),
                List.of(userN("u1", 10)), toolTurn("a1", "o1", "c1", SHORT));
        List<Message> norm = HistoryFlattener.normalize(all);
        int tokens = Compactor.estimateTokens(norm, 1.0);
        List<Message> out = new Compactor().compact(norm, 1.0, tokens - 100, 1);
        assertEquals(SHORT, obsText(out, "o0").length(), "远期短输出(≤掩码阈值)不该被掩码");
    }

    @Test
    void 已prune的observation占位符不被二次处理() {
        // prune 命中的 observation 在规范化视图里已是短占位符，视图轨不应再动它。
        String big = "y".repeat(OVER_CAP);
        Part.ToolCallPart tc = new Part.ToolCallPart("c0", "read", "{}",
                new Part.ToolState.Completed(1L, 99L, big));
        Message a = new Message("a0", Message.Role.ASSISTANT, null, List.of(tc), null,
                Message.FINISH_TOOL_CALLS, false, 1);
        List<Message> all = concat(List.of(userN("u0", 10)), List.of(a, Message.observation("o0", "c0", big)),
                List.of(userN("u1", 10)), toolTurn("a1", "o1", "c1", FAR_ONLY));
        List<Message> norm = HistoryFlattener.normalize(all);
        assertEquals(HistoryFlattener.PRUNED, obsText(norm, "o0"), "prune 占位符");
        int tokens = Compactor.estimateTokens(norm, 1.0);
        List<Message> out = new Compactor().compact(norm, 1.0, Math.max(1, tokens - 100), 1);
        assertEquals(HistoryFlattener.PRUNED, obsText(out, "o0"), "占位符不被二次掩码");
    }
}
