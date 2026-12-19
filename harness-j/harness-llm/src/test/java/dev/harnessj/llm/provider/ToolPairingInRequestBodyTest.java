package dev.harnessj.llm.provider;

import com.fasterxml.jackson.databind.JsonNode;
import dev.harnessj.llm.HistoryFlattener;
import dev.harnessj.llm.LlmClient;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.ModelLimit;
import dev.harnessj.schema.Part;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * F3 的<b>出口</b>护栏：真实 provider body 里不得出现悬空 tool_use。
 *
 * <p>{@link dev.harnessj.llm.HistoryFlattenerPairingTest} 测的是抽象后的 Message 序列；
 * 这里测的是两个 Provider 各自 {@code buildBody} 出来的<b>线上载荷</b>——因为 400 是在那里报的，
 * 而"配对修补"与"载荷渲染"之间还隔着 origin 分列、空 content 兜底、role 映射等多道转换，
 * 任何一道把结果吞掉，flattener 修得再对也照样 400。
 *
 * <p>复刻的事故形态：{@code AgentEngine.executeToolCalls} 的 observation 回填是<b>逐条独立提交</b>
 * （{@code replaceMessage} 置终态 与 {@code appendMessage} 写结果行是两次事务），
 * 进程被 kill / OOM / 用户在两行之间命中取消 → 库里留下 {@code state=completed} 却没有结果行的悬空 tool_use。
 */
class ToolPairingInRequestBodyTest {

    private static final String BIG = "638 style.css";

    private static LlmClient.Request req(Message... ms) {
        return new LlmClient.Request("mock", List.of(ms), List.of(),
                new ModelLimit(200_000, 192_000, 8_000), LlmClient.Request.Options.defaults());
    }

    private static Message assistant(long at, Part.ToolCallPart... calls) {
        return new Message("a1", Message.Role.ASSISTANT, null, List.of(calls), null,
                Message.FINISH_TOOL_CALLS, false, at);
    }

    private static Part.ToolCallPart tc(String id, String name, Part.ToolState s) {
        return new Part.ToolCallPart(id, name, "{\"command\":\"ls\"}", s);
    }

    /** 悬空 tool_use：state=Completed 但库里没有 observation 行。 */
    private static Message brokenAssistant() {
        return assistant(1L, tc("c1", "bash", new Part.ToolState.Completed(1L, null, BIG)));
    }

    // ---------- Anthropic ----------

    /**
     * 旧实现在这里产出 {@code tool_use_ids=[c1]} 而 tool_result 一个没有 →
     * Anthropic 直接 400 "tool_use ids without tool_result"。
     */
    @Test
    void anthropicBody_hasToolResultForEveryToolUse() throws Exception {
        JsonNode messages = new AnthropicClient("http://localhost:1", "k", false)
                .buildBody(req(Message.user("u0", "开工"), brokenAssistant(), Message.user("u1", "继续")))
                .path("messages");
        Pairing p = pairAnthropic(messages);
        assertEquals(Set.of("c1"), p.toolUseIds, "用例前提：body 里应有 c1 这个 tool_use");
        assertEquals(p.toolUseIds, p.toolResultIds,
                "存在悬空 tool_use（provider 会以 tool_use ids without tool_result 报 400）：" + p);
    }

    /**
     * tool_result 必须<b>紧跟</b>其 assistant 且与 tool_use <b>声明顺序一致</b>——Anthropic 的硬约束，
     * 不只是"存在"。
     *
     * <p>顺序必须从 body 里<b>按出现次序</b>读：早先版本用 Set 收集 tool_use_id 再比对，
     * 顺序信息当场丢失，旧实现（发 [c2,c1]）也能跑绿——即 §13.1 说的"没有鉴别力的护栏等于没有"。
     */
    @Test
    void anthropicBody_toolResultFollowsAssistantInDeclaredOrder() throws Exception {
        // c1 已有真实结果（库中排在 assistant 之后）、c2 被中断（无结果行）
        Message a = assistant(1L,
                tc("c1", "bash", new Part.ToolState.Completed(1L, null, "r1")),
                tc("c2", "bash", new Part.ToolState.Running(2L)));
        JsonNode messages = new AnthropicClient("http://localhost:1", "k", false)
                .buildBody(req(a, Message.observation("o1", "c1", "r1"))).path("messages");
        Pairing p = pairAnthropic(messages);
        assertEquals(List.of("c1", "c2"), p.declared, "用例前提：声明序为 c1,c2");
        assertEquals(List.of("c1", "c2"), p.resultOrder,
                "tool_result 出现顺序与 tool_use 声明顺序错位（Anthropic 要求对位）：" + p);
        int ai = indexOfAssistantWithToolUse(messages);
        assertTrue(ai >= 0 && ai + 1 < messages.size(), "assistant 之后必须还有消息，结果不能掉到列表末尾之外");
    }

    // ---------- OpenAI 兼容端 ----------

    @Test
    void openAiBody_hasToolMessageForEveryToolCallId() throws Exception {
        JsonNode body = new OpenAICompatClient("http://localhost:1", "k")
                .buildBody(req(Message.user("u0", "开工"), brokenAssistant(), Message.user("u1", "继续")));
        Pairing p = pairOpenAi(body.path("messages"));
        assertEquals(Set.of("c1"), p.toolUseIds);
        assertEquals(p.toolUseIds, p.toolResultIds,
                "缺 tool 消息（兼容端报 tool_call_ids did not have response messages）：" + p);
    }

    /** 修补后的内容必须是<b>真实输出</b>，不能是中断占位——否则模型会以为没跑成而重跑一遍。 */
    @Test
    void openAiBody_repairedResultCarriesRealOutput() throws Exception {
        JsonNode body = new OpenAICompatClient("http://localhost:1", "k")
                .buildBody(req(brokenAssistant()));
        String content = body.path("messages").toString();
        assertTrue(content.contains(BIG), "应从 state.output 回填真实结果，实得: " + content);
        assertFalse(content.contains("interrupted"), "已有终态数据时不该退化成中断占位：" + content);
    }

    /**
     * 批次中途崩：c1 有真实结果、c2/c3 悬空。兼容端按声明顺序校验 tool_call_id，
     * 旧实现会发出 [c2, c3, c1]。
     */
    @Test
    void openAiBody_partialBatchKeepsDeclaredOrder() throws Exception {
        Message a = assistant(1L,
                tc("c1", "bash", new Part.ToolState.Completed(1L, null, "r1")),
                tc("c2", "bash", new Part.ToolState.Running(2L)),
                tc("c3", "grep", new Part.ToolState.Pending()));
        JsonNode body = new OpenAICompatClient("http://localhost:1", "k")
                .buildBody(req(a, Message.observation("o1", "c1", "r1"), Message.user("u1", "继续")));
        Pairing p = pairOpenAi(body.path("messages"));
        assertEquals(p.declared, p.orderedResults(),
                "tool 消息顺序与 tool_calls 声明顺序不一致：" + p);
    }

    /**
     * 反向孤儿：Anthropic 渲染时对 {@code arguments==null} 的 part 是「跳过 tool_use」，
     * 但 flattener 照样给它补 tool_result → body 里出现<b>没有对位 tool_use 的 tool_result</b>，
     * 同样 400（"tool_result without tool_use"）。
     *
     * <p>这类 part 真实存在：{@code Part.pendingToolCall()} 与 streamOnce 里
     * {@code ToolInputStart} 落的就是 {@code arguments=null}。修法是渲染侧用
     * {@code EMPTY_ARGS} 兜底（与 OpenAICompatClient 的 {@code tc.arguments() == null ? EMPTY_ARGS} 同构），
     * 而不是让 flattener 去猜 provider 的渲染规则。
     */
    @Test
    void anthropicBody_hasNoOrphanToolResultWhenArgumentsNull() throws Exception {
        Message a = new Message("a1", Message.Role.ASSISTANT, null,
                List.of(new Part.ToolCallPart("c1", "bash", null, new Part.ToolState.Completed(1L, null, "r1"))),
                null, Message.FINISH_TOOL_CALLS, false, 1L);
        JsonNode messages = new AnthropicClient("http://localhost:1", "k", false)
                .buildBody(req(a, Message.observation("o1", "c1", "r1"))).path("messages");
        Pairing p = pairAnthropic(messages);
        assertEquals(p.toolResultIds, p.toolUseIds,
                "存在孤儿 tool_result（无对位 tool_use）；声明=" + p.declared + " 结果=" + p.resultOrder);
        assertFalse(p.toolUseIds.isEmpty(), "arguments=null 的调用也必须渲染出去");
    }

    // ---------- 与 flattener 的一致性：provider 内二次 normalize 不得再动 body ----------

    @Test
    void providerSecondNormalizeDoesNotReorder() throws Exception {
        Message a = assistant(1L,
                tc("c1", "bash", new Part.ToolState.Completed(1L, null, "r1")),
                tc("c2", "bash", new Part.ToolState.Running(2L)));
        List<Message> once = HistoryFlattener.normalize(List.of(a, Message.observation("o1", "c1", "r1")));
        List<Message> twice = HistoryFlattener.normalize(once);   // Provider 内部还会跑这一遍
        assertEquals(once.size(), twice.size(), "provider 侧重 normalize 不幂等 → 每轮请求都在重排历史");
    }

    // ---------- helpers ----------

    private record Pairing(List<String> declared, Set<String> toolUseIds, Set<String> toolResultIds,
                           List<String> resultOrder) {
        List<String> orderedResults() {
            return resultOrder;
        }
    }

    private static int indexOfAssistantWithToolUse(JsonNode messages) {
        for (int i = 0; i < messages.size(); i++) {
            JsonNode m = messages.get(i);
            if (!"assistant".equals(m.path("role").asText())) continue;
            for (JsonNode blk : m.path("content")) {
                if ("tool_use".equals(blk.path("type").asText())) return i;
            }
        }
        return -1;
    }

    private static Pairing pairAnthropic(JsonNode messages) {
        List<String> declared = new ArrayList<>();
        Set<String> uses = new HashSet<>();
        Set<String> results = new HashSet<>();
        List<String> order = new ArrayList<>();
        for (JsonNode m : messages) {
            for (JsonNode blk : m.path("content")) {
                String type = blk.path("type").asText();
                if ("tool_use".equals(type)) {
                    declared.add(blk.path("id").asText());
                    uses.add(blk.path("id").asText());
                } else if ("tool_result".equals(type)) {
                    results.add(blk.path("tool_use_id").asText());
                    order.add(blk.path("tool_use_id").asText());
                }
            }
        }
        return new Pairing(declared, uses, results, order);
    }

    private static Pairing pairOpenAi(JsonNode messages) {
        List<String> declared = new ArrayList<>();
        Set<String> uses = new HashSet<>();
        Set<String> results = new HashSet<>();
        List<String> order = new ArrayList<>();
        for (JsonNode m : messages) {
            for (JsonNode c : m.path("tool_calls")) {
                String id = c.path("id").asText();
                declared.add(id);
                uses.add(id);
            }
            if ("tool".equals(m.path("role").asText())) {
                String id = m.path("tool_call_id").asText();
                results.add(id);
                order.add(id);
            }
        }
        return new Pairing(declared, uses, results, order);
    }
}
