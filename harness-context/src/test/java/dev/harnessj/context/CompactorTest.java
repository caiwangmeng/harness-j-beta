package dev.harnessj.context;

import dev.harnessj.schema.Message;
import dev.harnessj.schema.Part;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 视图整形：token 比例水位（含下限）+ 按轮保护区。远期工具输出整段掩码（保留长度）、近端超 cap 掐头去尾。
 */
class CompactorTest {

    private static Message userN(String id, int len) {
        return Message.user(id, "x".repeat(len));
    }

    /** assistant 带一个已完成工具输出（指定长度）。 */
    private static Message toolTurn(String id, String callId, int outLen) {
        Part.ToolState.Completed done = new Part.ToolState.Completed(1L, null, "y".repeat(outLen));
        Part.ToolCallPart tc = new Part.ToolCallPart(callId, "read", "{}", done);
        return new Message(id, Message.Role.ASSISTANT, null, List.of(tc), null,
                Message.FINISH_TOOL_CALLS, false, System.currentTimeMillis());
    }

    @Test
    void 未超水位原样返回同一引用() {
        List<Message> all = List.of(Message.system("s", "sys"), userN("0", 50), toolTurn("a", "c1", 80));
        // ratio=1 → ~130 token，水位 10000 → 不触发，返回同一 list。
        List<Message> out = new Compactor().compact(all, 1.0, 10_000, 2);
        assertSame(all, out, "未超水位不做副本");
    }

    @Test
    void 超水位后整段掩码远期工具输出() {
        // 两轮：[user0, toolOld(500)] [user1, toolNew(500)]，保护区 1 轮 → 远期 toolOld 被整段掩码、toolNew 保留。
        List<Message> all = List.of(
                userN("u0", 10), toolTurn("a0", "c0", 500),
                userN("u1", 10), toolTurn("a1", "c1", 500));
        int tokens = Compactor.estimateTokens(all, 1.0);
        List<Message> out = new Compactor().compact(all, 1.0, tokens - 100, 1); // 逼出"超水位"
        assertNotSame(all, out);
        // 远期工具输出被替换成占位符（含长度数字、变短）；文本含"原始长度"。
        String old = ((Part.ToolCallPart) out.get(1).parts().get(0))
                .state() instanceof Part.ToolState.Completed c ? c.output() : "";
        assertTrue(old.length() < 500 && old.contains("原始长度"), "远期应被整段掩码: " + old);
        // 保护区(最后一轮)工具输出未变。
        String nw = ((Part.ToolCallPart) out.get(3).parts().get(0))
                .state() instanceof Part.ToolState.Completed c ? c.output() : "";
        assertEquals(500, nw.length(), "保护区工具输出不整段掩码");
    }

    @Test
    void 保护区超cap的长输出掐头去尾() {
        // 单轮，保护 1 轮 → 该轮工具输出落在保护区，>1000 → 头500+…+尾500。
        List<Message> all = List.of(userN("u0", 10), toolTurn("a0", "c0", 4000));
        int tokens = Compactor.estimateTokens(all, 1.0);
        List<Message> out = new Compactor().compact(all, 1.0, tokens - 100, 1);
        String o = ((Part.ToolCallPart) out.get(1).parts().get(0))
                .state() instanceof Part.ToolState.Completed c ? c.output() : "";
        assertTrue(o.contains("掐头去尾"), "保护区超长应掐头去尾: " + o.substring(0, Math.min(60, o.length())));
        assertTrue(o.length() < 4000 && o.length() >= 1000, "头500+尾500+占位: len=" + o.length());
    }

    @Test
    void 按轮保护而非固定条数() {
        // 一个 assistant 轮含 6 条工具输出；下一轮 user 起于 index 8。保护最近 1 轮 → 前 8 条全为远期。
        List<Message> big = new java.util.ArrayList<>();
        big.add(userN("u0", 10));
        for (int i = 0; i < 7; i++) big.add(toolTurn("a" + i, "c" + i, 400));
        big.add(userN("u1", 10));
        big.add(toolTurn("aX", "cX", 400));
        int tokens = Compactor.estimateTokens(big, 1.0);
        List<Message> out = new Compactor().compact(big, 1.0, tokens - 50, 1);
        // protectStartByTurns(,1)：倒数第 1 个 user 轮起点 = 8 → 0..7 远期掩码。
        int ps = Compactor.protectStartByTurns(big, 1);
        assertEquals(8, ps);
        // index 8 是本轮 user（非工具），index 9 是本轮工具输出，应原样保留（400）。
        String kept = ((Part.ToolCallPart) out.get(9).parts().get(0))
                .state() instanceof Part.ToolState.Completed c ? c.output() : "";
        assertEquals(400, kept.length(), "最近一轮不被整段掩码");
    }

    @Test
    void 无user轮则全保护不掩码() {
        List<Message> all = List.of(Message.assistant("a"), toolTurn("a0", "c0", 5000));
        // 没有 user 轮起点 → protectStart = size → 没有"远期"，工具输出仅可能走保护区掐头去尾。
        assertEquals(all.size(), Compactor.protectStartByTurns(all, 2));
    }

    @Test
    void 短工具输出低于掩码阈值不动() {
        // 远期但 out ≤200 字符（短、高信号）→ 不整段掩码。
        List<Message> all = List.of(
                userN("u0", 10), toolTurn("a0", "c0", 100),
                userN("u1", 10), toolTurn("a1", "c1", 100));
        int tokens = Compactor.estimateTokens(all, 1.0);
        List<Message> out = new Compactor().compact(all, 1.0, tokens - 100, 1);
        String o = ((Part.ToolCallPart) out.get(1).parts().get(0))
                .state() instanceof Part.ToolState.Completed c ? c.output() : "";
        assertEquals(100, o.length(), "远期短输出(≤200)不该被掩码");
    }
}
