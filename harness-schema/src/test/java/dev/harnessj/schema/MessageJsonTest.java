package dev.harnessj.schema;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MessageJsonTest {

    @Test
    void roundTripsAllPartTypes() {
        Message m = new Message("x", Message.Role.ASSISTANT, null,
                List.of(new Part.Text("hi", false), new Part.Reasoning("r", 1, 2),
                        new Part.ToolCallPart("c", "bash", "{\"a\":1}", new Part.ToolState.Completed(5, 7L, "out")),
                        new Part.StepFinish(new Message.Usage(1, 2, 3, 4, 5), "sha"),
                        new Part.CompactionTask(true, false, true, "t1")),
                new Message.Usage(9, 8, 7, 6, 5), "tool-calls", true, 123);
        Message back = MessageJson.fromJson(MessageJson.toJson(m));
        assertEquals(m, back, "所有字段与 5 类 part 无损往返");
    }

    @Test
    void observationCarriesToolCallId() {
        Message o = Message.observation("o", "call_9", "result");
        assertEquals("call_9", MessageJson.fromJson(MessageJson.toJson(o)).toolCallId());
    }

    /* ---------------- 历史回放视图：截断 + seq（历史分页方案 §3.3） ---------------- */

    /** 造一条各字段都超长的消息：text / reasoning / tool.arguments / state.output / state.error。 */
    private static Message longMessage() {
        String big = "字".repeat(5000);
        return new Message("m1", Message.Role.ASSISTANT, null, List.of(
                new Part.Text(big, false),
                new Part.Reasoning(big, 1, 2),
                new Part.ToolCallPart("c1", "edit_file", "{\"old_text\":\"" + big + "\"}",
                        new Part.ToolState.Completed(5, null, big)),
                new Part.ToolCallPart("c2", "bash", "{\"command\":\"ls\"}",
                        new Part.ToolState.Failed(6, big, false)),
                new Part.CompactionTask(true, false, true, "t1")),
                new Message.Usage(1, 2, 3, 4, 5), "stop", false, 123);
    }

    @Test
    void 历史视图补seq并截断长字段() throws Exception {
        var n = new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(MessageJson.toHistoryJson(longMessage(), 210, 4000));
        assertEquals(210, n.path("seq").asInt(), "游标必须带上：前端按 seq 回源 /api/raw");
        assertEquals("ASSISTANT", n.path("role").asText());

        var parts = n.path("parts");
        for (int i = 0; i < 2; i++) {   // text / reasoning
            var p = parts.get(i);
            assertEquals(4000, p.path("text").asText().length(), "第 " + i + " 个 part 未按阈值截断");
            assertTrue(p.path("cut").asBoolean(), "截断必须标 cut，前端据此决定是否给「展开全文」");
            assertEquals(5000, p.path("rawLen").asInt(), "rawLen 是原字符数，页面显示「共 N 字符」靠它");
        }
        var tool = parts.get(2);        // Completed：arguments + state.output
        assertTrue(tool.path("cut").asBoolean(), "arguments 才是 edit_file diff 的原料，不截就等于没截");
        // 关键：截断后的 arguments 必须**仍是合法 JSON**，且长度被压到阈值附近。
        // 整串 substring 会让前端 parseArgs 失败 → diff 算不出、展开入口挂不上（实测踩过）。
        String args = tool.path("arguments").asText();
        assertTrue(args.length() <= 4200, "arguments 需受 maxChars 约束，实得 " + args.length());
        var reparsed = new com.fasterxml.jackson.databind.ObjectMapper().readTree(args);
        assertTrue(reparsed.isObject(), "截断后的 arguments 必须还能被 JSON.parse");
        int kept = reparsed.path("old_text").asText().length();
        assertTrue(kept > 1000 && kept < 5000, "长值要切到预算内但保留有效预览，实得 " + kept);
        assertEquals(4000, tool.path("state").path("output").asText().length());
        assertTrue(tool.path("state").path("cut").asBoolean(), "标记打在承载该字段的对象上，前端才知道是哪块被切");

        var failed = parts.get(3);      // Failed：state.error
        assertFalse(failed.path("arguments").has("cut"), "arguments 未超限就不该多写字段");
        assertEquals(4000, failed.path("state").path("error").asText().length());
        assertTrue(failed.path("state").path("cut").asBoolean());

        // compaction 是小对象：不截断、不补标记
        var comp = parts.get(4);
        assertEquals("compaction", comp.path("k").asText());
        assertFalse(comp.has("cut"), "小对象不得被打上截断标记");
        assertEquals("t1", comp.path("tailStartId").asText());
    }

    @Test
    void 未超限的视图不写任何多余字段() {
        Message small = new Message("m2", Message.Role.ASSISTANT, null,
                List.of(new Part.Text("短", false),
                        new Part.ToolCallPart("c", "bash", "{\"cmd\":\"ls\"}",
                                new Part.ToolState.Completed(1, null, "ok"))),
                null, "stop", false, 1);
        String json = MessageJson.toHistoryJson(small, 7, 4000);
        assertFalse(json.contains("\"cut\""), "没截断却写 cut → 前端会渲染出点不动的「展开全文」");
        assertFalse(json.contains("rawLen"));
        assertTrue(json.contains("\"seq\":7"));
        // 视图不许顺手改内容：除 seq 外应与落库真源等价
        // seq 追加在对象尾部（put 在 readTree 之后），剥掉它之后视图必须与落库真源逐字符等价
        assertEquals(MessageJson.toJson(small), json.replace(",\"seq\":7", ""));
    }

    @Test
    void maxChars非正视为不截断() {
        // maxChars<=0 = all=1 排障回退的口径：拿到与落库真源等价的完整视图，不必再写第二套序列化
        String full = MessageJson.toJson(longMessage());
        assertEquals(full, MessageJson.toHistoryJson(longMessage(), 0, 0), "seq<=0 时不得凭空多写字段");
        // seq 打在对象尾部（put 在 readTree 之后），故只断言"完整正文原样在"+游标存在
        String view = MessageJson.toHistoryJson(longMessage(), 3, 0);
        assertTrue(view.contains("\"seq\":3"));
        assertTrue(view.contains("字".repeat(5000)), "maxChars<=0 时 5000 字必须一个不少");
        assertFalse(MessageJson.toHistoryJson(longMessage(), 0, -1).contains("\"cut\""), "非正阈值一律不截断");
    }

    @Test
    void 多键与嵌套入参按叶子平摊且保持可解析() throws Exception {
        // write_file / task 这类工具入参有多个长字段，甚至有数组：必须每个叶子都切到
        // 预算内，整体仍 <~maxChars，且 JSON 骨架（含非字符串值）原样保留。
        String big = "A".repeat(20000);
        String args = "{\"path\":\"/x/y.ts\",\"content\":\"" + big + "\","
                + "\"todos\":[\"t1\",\"" + big + "\"],\"limit\":5,\"flag\":true}";
        Message m = new Message("m3", Message.Role.ASSISTANT, null, List.of(
                new Part.ToolCallPart("c", "write_file", args, new Part.ToolState.Completed(1, null, "ok"))),
                null, "stop", false, 1);
        var n = new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(MessageJson.toHistoryJson(m, 5, 4000));
        var tool = n.path("parts").get(0);
        assertTrue(tool.path("cut").asBoolean());
        String got = tool.path("arguments").asText();
        assertTrue(got.length() <= 4100, "整体长度受阈值约束，实得 " + got.length());
        var back = new com.fasterxml.jackson.databind.ObjectMapper().readTree(got);
        assertEquals("/x/y.ts", back.path("path").asText(), "短值不该被动");
        assertEquals(5, back.path("limit").asInt(), "非字符串值原样保留");
        assertTrue(back.path("flag").asBoolean());
        int c1 = back.path("content").asText().length();
        int c2 = back.path("todos").get(1).asText().length();
        // 灌水式预算：两个 20000 的长叶均分余量，短的（"/x/y.ts"、"t1"）切不动就退出分母，
        // 所以份额只跟"真要切的叶子数"有关——断言不变量而不是写死数字（写死等于把算法钉成一个特例）。
        assertEquals(c1, c2, "同为超长叶子应拿到相同份额（数组里的长字符串同样要切）");
        assertTrue(c1 > 1500 && c1 < 2100, "份额 = 余量 / 长叶数，实得 " + c1);
        assertEquals("t1", back.path("todos").get(0).asText(), "短值不该被动");
    }

    @Test
    void 本来就不是JSON的入参退回整串截断() {
        String junk = "not json at all " + "Z".repeat(9000);
        Message m = new Message("m4", Message.Role.ASSISTANT, null, List.of(
                new Part.ToolCallPart("c", "bash", junk, new Part.ToolState.Completed(1, null, "ok"))),
                null, "stop", false, 1);
        String json = MessageJson.toHistoryJson(m, 6, 4000);
        assertTrue(json.contains("\"cut\":true"), "非 JSON 入参也要如实标 cut");
        assertTrue(json.contains("\"rawLen\":9016"));
    }

    @Test
    void 键名本身超预算时整成员丢弃仍受阈值约束() throws Exception {
        // 只切字符串叶子救不了"装不下的不是值而是结构"的入参：401 个键的骨架单独就 27KB。
        // 必须整成员丢弃才能同时保住「可 JSON.parse」与「页体积有界」两条。
        StringBuilder junk = new StringBuilder("{");
        for (int i = 0; i < 400; i++) {
            junk.append("\"k").append(i).append("\":\"").append("V".repeat(60)).append("\",");
        }
        junk.append("\"z\":\"").append("Z".repeat(50000)).append("\"}");
        Message m = new Message("mx", Message.Role.ASSISTANT, null, List.of(
                new Part.ToolCallPart("cx", "t", junk.toString(), new Part.ToolState.Completed(1, null, "ok"))),
                null, "stop", false, 1);
        var n = new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(MessageJson.toHistoryJson(m, 1, 4000));
        String args = n.path("parts").get(0).path("arguments").asText();
        var back = new com.fasterxml.jackson.databind.ObjectMapper().readTree(args);
        assertTrue(back.isObject(), "极端结构也必须仍是合法 JSON");
        assertTrue(args.length() <= 4000, "整体必须回到阈值内，实得 " + args.length());
        assertTrue(n.path("parts").get(0).path("cut").asBoolean());
        assertEquals(junk.length(), n.path("parts").get(0).path("rawLen").asInt(),
                "rawLen 报的是原始入参字符数（不是被保留的那部分）");
        // 只删到"够装"为止，而不是把入参清空：401 个键应留下一部分
        assertTrue(back.size() >= 1 && back.size() < 401,
                "整成员丢弃要刚好够预算即停，实得 size=" + back.size());
    }

    @Test
    void 截断统计回填给调用方打点() {
        long[] out = new long[2];
        MessageJson.toHistoryJson(longMessage(), 1, 4000, out);
        assertEquals(5, out[0], "text/reasoning/arguments/output/error 各切一次");
        // 最大 rawLen = arguments 的字符数（含 {"old_text":"..."} 的 JSON 包裹，比内层文本长）：
        // 它必须如实反映"被切字段本身有多大"，页面据此显示「原文 N 字符」。
        assertEquals(5015, out[1], "最大 rawLen 用于判断视图失真程度");

        long[] none = new long[2];
        MessageJson.toHistoryJson(Message.user("u", "hi"), 1, 4000, none);
        assertEquals(0, none[0], "没截就不该计数");
    }

    @Test
    void 历史视图仍可被同一套解码读回() {
        // 视图多了 seq/cut/rawLen 三个键，provider/store 的 fromJson 必须照旧能吃（前端回源后
        // 走的也是这条解码路径），否则展开原文就炸。
        Message back = MessageJson.fromJson(MessageJson.toHistoryJson(longMessage(), 9, 4000));
        assertEquals("m1", back.id());
        assertEquals(5, back.parts().size());
    }
}
