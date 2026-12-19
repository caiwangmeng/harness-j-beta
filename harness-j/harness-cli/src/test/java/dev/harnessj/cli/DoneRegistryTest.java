package dev.harnessj.cli;

import dev.harnessj.common.WebDefaults;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 侧栏「本轮已答完」登记的后端侧规则。
 *
 * <p>这三条是最容易在改动中静默破掉、且前端测试抓不到的：
 * ① 容量淘汰必须丢最老的（丢了最新的就等于把刚完成的任务提醒弄没）；
 * ② 同会话重跑必须刷新位次（否则老位次 + 新内容会在下一次容量淘汰时被牺牲）；
 * ③ 正在运行的会话不得出现在 done 段（上一轮的"已完成"对正在干新活的会话是错误信息）。
 */
class DoneRegistryTest {

    private static ServeCommand.DoneRec rec(long at, String stop, String q, String a) {
        return new ServeCommand.DoneRec(at, stop, q, a);
    }

    /** 恒不跳过：单测里只关心渲染与淘汰本身。 */
    private static final java.util.function.Predicate<String> NONE = (s) -> false;

    @Test
    void 重复登记同一会话应刷新位次并覆盖内容() {
        Map<String, ServeCommand.DoneRec> m = new LinkedHashMap<>();
        ServeCommand.putDone(m, "s1", rec(1L, "natural", "旧提问", "旧答案"));
        ServeCommand.putDone(m, "s2", rec(2L, "natural", "b", "b"));
        ServeCommand.putDone(m, "s1", rec(3L, "blocked", "新提问", "新答案"));

        assertEquals(2, m.size(), "同键不该占两条");
        // 关键：重新登记后 s1 必须落到队尾（最新）。若 LinkedHashMap 的"put 同键不移动"
        // 没有被先 remove 破掉，s1 仍排在 s2 前，容量一满就会被淘汰。
        assertEquals("s2", m.keySet().iterator().next(), "s1 重跑后应变成最新，队首应是 s2");
        assertEquals(3L, m.get("s1").at());
        assertEquals("blocked", m.get("s1").stopReason());
        assertEquals("新答案", m.get("s1").a());
    }

    @Test
    void 超容量应淘汰最老的登记() {
        Map<String, ServeCommand.DoneRec> m = new LinkedHashMap<>();
        int cap = WebDefaults.DEF_DONE_MAX;
        for (int i = 1; i <= cap + 5; i++) {
            ServeCommand.putDone(m, "s" + i, rec(i, "natural", "q" + i, "a" + i));
        }
        assertEquals(cap, m.size(), "必须收敛在容量上限，不许无界增长");
        assertFalse(m.containsKey("s1"), "最老的应被淘汰");
        assertTrue(m.containsKey("s" + (cap + 5)), "最新的必须留着");
        assertEquals("s6", m.keySet().iterator().next(), "淘汰后队首应是存活的最老一条");
    }

    @Test
    void 正在运行的会话不应出现在done段() {
        Map<String, ServeCommand.DoneRec> m = new LinkedHashMap<>();
        ServeCommand.putDone(m, "s1", rec(1L, "natural", "q1", "a1"));
        ServeCommand.putDone(m, "s2", rec(2L, "natural", "q2", "a2"));
        Set<String> busy = Set.of("s2");

        String json = ServeCommand.doneJson(m, busy::contains);
        assertEquals(1, ServeCommand.doneCount(m, busy::contains));
        assertTrue(json.contains("\"s1\""));
        assertFalse(json.contains("s2"), "运行中的会话不得报「已完成」: " + json);
    }

    @Test
    void 空登记应给出合法的空对象() {
        Map<String, ServeCommand.DoneRec> m = new LinkedHashMap<>();
        assertEquals("{}", ServeCommand.doneJson(m, NONE));
        assertEquals(0, ServeCommand.doneCount(m, NONE));
    }

    @Test
    void 摘要字段含引号换行与中文应产出可解析的JSON() {
        // /api/waiting 是裸拼字符串，这几个字符正是把响应打红的经典组合。
        // 提问/回答都是模型与用户的原文，出现频率极高（代码片段、报错、中文全都有）。
        Map<String, ServeCommand.DoneRec> m = new LinkedHashMap<>();
        ServeCommand.putDone(m, "s\"1", rec(9L, "llm_error: bad \\ path", "含\"引号\"与\n换行 的中文提问", "答：`a|b` \"c\""));
        String json = ServeCommand.doneJson(m, NONE);
        var parsed = toJson(json);
        assertTrue(parsed.containsKey("s\"1"), "键里的引号必须被转义: " + json);
        assertEquals(9L, parsed.get("s\"1").path("at").asLong());
        assertEquals("含\"引号\"与\n换行 的中文提问", parsed.get("s\"1").path("q").asText());
    }

    /** 用项目自带的 Jackson 解析（与前端 JSON.parse 同等严格），而不是自己写断言字符串。 */
    private static Map<String, com.fasterxml.jackson.databind.JsonNode> toJson(String json) {
        try {
            var root = new com.fasterxml.jackson.databind.ObjectMapper().readTree(json);
            var out = new java.util.LinkedHashMap<String, com.fasterxml.jackson.databind.JsonNode>();
            root.fields().forEachRemaining(e -> out.put(e.getKey(), e.getValue()));
            return out;
        } catch (Exception bad) {
            throw new AssertionError("done 段不是合法 JSON: " + json + " ← " + bad);
        }
    }

    @Test
    void 收尾摘要应压平空白并限长() {
        assertEquals("", ServeCommand.doneLead(null));
        assertEquals("", ServeCommand.doneLead("   \n  "));
        // \s+ 折叠：换行与连续空格各归成一个空格（不是删掉空格）
        assertEquals("一行话 两个 空格", ServeCommand.doneLead("一行话\n两个  空格"));
        String longText = "字".repeat(WebDefaults.DEF_DONE_ANSWER_CHARS * 3);
        String cut = ServeCommand.doneLead(longText);
        assertEquals(WebDefaults.DEF_DONE_ANSWER_CHARS + 1, cut.length(), "超长必须截断并补省略号");
        assertTrue(cut.endsWith("…"));
        // 恰好在临界长度上不该多出省略号（否则前端 title 里会出现"…但其实没截"）
        String exact = "字".repeat(WebDefaults.DEF_DONE_ANSWER_CHARS);
        assertEquals(exact, ServeCommand.doneLead(exact));
    }
}
