package dev.harnessj.context;

import dev.harnessj.llm.HistoryFlattener;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.Part;
import dev.harnessj.schema.ToolDefinition;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * body 文本计量：分子分母同源——只数 system/tools schema/Text part/ToolCallPart.arguments，
 * 不含 reasoning（不回放）与 JSON 结构字符；增量剔除每轮重生的 system 段。
 */
class PromptSizerTest {

    private static Message assistant(String id, List<Part> parts, Message.Usage u) {
        return new Message(id, Message.Role.ASSISTANT, null, parts, u, Message.FINISH_TOOL_CALLS, false, 0);
    }

    @Test
    void 三段体积各归其位() {
        Message sys = Message.system("s1", "0123456789");                 // 10
        Message user = Message.user("u1", "abc");                          // 3
        Message obs = Message.observation("o1", "c1", "hello");            // 5
        Message asst = assistant("a1", List.of(
                new Part.Text("xy", false),                                // 2
                new Part.Reasoning("this reasoning must NOT count", 0, 0), // 0
                new Part.ToolCallPart("c1", "bash", "{\"a\":1}", new Part.ToolState.Running(0))),
                new Message.Usage(1, 1, 0, 0, 0));                        // name(4)+args(7)=11
        ToolDefinition t = new ToolDefinition("bash", "run", "{\"type\":\"object\"}"); // 4+3+17=24

        PromptSizer.Budget b = PromptSizer.measure(List.of(sys, user, asst, obs), List.of(t));
        assertEquals(10, b.system());
        assertEquals(24, b.tools());
        assertEquals(3 + (2 + 4 + 7) + 5, b.history(), "reasoning 不计入 body");
        assertEquals(10 + 24 + 21, b.total());
    }

    @Test
    void 增量取锚点自身与其后非system消息并跳过重生system段() {
        // system 段 id 字典序在锚点之后（每轮新生成），必须被 deltaSince 剔除。
        Message oldSys = Message.system("000", "IGNORED");
        Message user = Message.user("a1", "hi");                                    // 2, 锚点之前（a1 < m5）
        Message anchor = assistant("m5", List.of(
                new Part.Text("answer", false),                                     // 6
                new Part.ToolCallPart("c1", "read", "{\"p\":\"x\"}",
                        new Part.ToolState.Completed(0, null, "ignored output"))), null); // name(4)+args(9)
        Message freshSys = Message.system("z9", "SHOULD NOT COUNT");                // id > m5 但 role=SYSTEM
        Message obs = Message.observation("m6", "c1", "x".repeat(100));             // 100
        Message steer = Message.user("m7", "stop");                                 // 4

        long delta = PromptSizer.deltaSince(List.of(oldSys, user, anchor, freshSys, obs, steer), anchor);
        assertEquals(6 + 4 + 9 + 100 + 4, delta);
    }

    @Test
    void 锚点为null无增量() {
        assertEquals(0, PromptSizer.deltaSince(List.of(Message.user("u1", "x")), null));
    }

    @Test
    void 计量作用于规范化视图_prune占位符不入分母() {
        // prune 命中的 observation 在真实 body 里是占位符；分母若按全文计将系统性虚大
        // → ratio 被压向钳制下限 → 增量漏判。引擎先 normalize 再 measure，此处锁定该语义。
        String big = "z".repeat(5_000);
        Message anchor = assistant("a0", List.of(new Part.Text("go", false)), null);
        Message asst = assistant("a1", List.of(
                new Part.ToolCallPart("c1", "bash", "{}",
                        new Part.ToolState.Completed(1, 1L, big))), null); // compactedAt≠null → 已 prune
        Message obs = Message.observation("o1", "c1", big);
        List<Message> raw = List.of(anchor, asst, obs);
        List<Message> body = HistoryFlattener.normalize(raw);

        int rawChars = PromptSizer.measure(raw, List.of()).history();
        int bodyChars = PromptSizer.measure(body, List.of()).history();
        assertEquals(2 + 4 + 2 + HistoryFlattener.PRUNED.length(), bodyChars, "锚点2 + name+args + 占位符");
        assertEquals(rawChars - bodyChars, big.length() - HistoryFlattener.PRUNED.length(),
                "分母差 = prune 省下的字符");

        // 增量判定同样只应数占位符后的真实字符
        assertEquals(bodyChars, PromptSizer.deltaSince(body, anchor));
        assertEquals(rawChars, PromptSizer.deltaSince(raw, anchor));
    }
}
