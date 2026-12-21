package dev.harnessj.llm.provider;

import dev.harnessj.ctx.Ctx;
import dev.harnessj.schema.LlmEvent;
import dev.harnessj.schema.Message;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 收口分类（P0-1A）：provider 必须把「模型真说完 / 被 max_tokens 截断 / 安全拒绝 / SSE 掐流」
 * 分成不同取值。历史上这四者在 AnthropicClient 里都走
 * {@code switch(String.valueOf(stop[0])) → default → FINISH_STOP}（null 还会变成字符串 "null"），
 * 于是截断与掐流一律伪装成"自然结束"——实测 7 次半句收口无从归因，只能靠人肉比对
 * 「对外文本是不是以冒号结尾」。见《历史迭代/20261220_飞书会话反复中断-半句收口根因.md》。
 */
class FinishReasonClassificationTest {

    private final AnthropicClient anthropic = new AnthropicClient("https://api.invalid", "k");
    private final OpenAICompatClient openai = new OpenAICompatClient("https://api.invalid", "k");

    private static InputStream sse(String... lines) {
        StringBuilder sb = new StringBuilder();
        for (String l : lines) sb.append("data: ").append(l).append("\n\n");
        return new ByteArrayInputStream(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static String finishOf(List<LlmEvent> evts) {
        String f = null;
        for (LlmEvent e : evts) if (e instanceof LlmEvent.Finish f2) f = f2.finishReason();
        return f;
    }

    // ---------------------------------------------------------------- Anthropic

    private String anth(String... lines) throws Exception {
        List<LlmEvent> got = new ArrayList<>();
        anthropic.parseSse(Ctx.background(), sse(lines), got::add);
        return finishOf(got);
    }

    private static final String ANTH_START =
            "{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":10,\"output_tokens\":1}}}";
    private static final String ANTH_DELTA =
            "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"END\"},\"usage\":{\"output_tokens\":42}}";
    private static final String ANTH_STOP = "{\"type\":\"message_stop\"}";

    @Test
    void endTurnIsNaturalStop() throws Exception {
        assertEquals(Message.FINISH_STOP, anth(ANTH_START,
                "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\"}}",
                "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"答完了\"}}",
                "{\"type\":\"content_block_stop\",\"index\":0}",
                ANTH_DELTA.replace("END", "end_turn"), ANTH_STOP));
    }

    @Test
    void maxTokensIsLengthNotStop() throws Exception {
        assertEquals(Message.FINISH_LENGTH, anth(ANTH_START,
                ANTH_DELTA.replace("END", "max_tokens"), ANTH_STOP));
    }

    @Test
    void refusalIsTerminalButDistinct() throws Exception {
        assertEquals(Message.FINISH_REFUSAL, anth(ANTH_START,
                ANTH_DELTA.replace("END", "refusal"), ANTH_STOP));
    }

    @Test
    void toolUseStillMapsToToolCalls() throws Exception {
        assertEquals(Message.FINISH_TOOL_CALLS, anth(ANTH_START,
                ANTH_DELTA.replace("END", "tool_use"), ANTH_STOP));
    }

    /** 流走到一半就 EOF（没 message_delta 也没 message_stop）⇒ 真掐流，必须区别于 stop。 */
    @Test
    void sseEndedEarlyIsTruncatedNotStop() throws Exception {
        assertEquals(Message.FINISH_STREAM_TRUNCATED, anth(ANTH_START,
                "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\"}}",
                "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"现在写\"}}"));
    }

    /**
     * SE-4 护栏：走到了 message_stop 却完全没带 stop_reason —— 这是网关方言（内容其实是完整的），
     * 判成非终态会让每一轮都白白多跑一次并烧一份钱，所以必须按 stop 放行。
     */
    @Test
    void dialectWithoutStopReasonDegradesToStop() throws Exception {
        assertEquals(Message.FINISH_STOP, anth(ANTH_START, ANTH_STOP));
    }

    /** 未知方言值同样降级放行：判据本身不该成为新的中断源。 */
    @Test
    void unknownStopReasonDegradesToStop() throws Exception {
        assertEquals(Message.FINISH_STOP, anth(ANTH_START,
                ANTH_DELTA.replace("END", "some_new_vendor_value"), ANTH_STOP));
    }

    // ------------------------------------------------------------------ OpenAI

    private String opai(String... lines) throws Exception {
        List<LlmEvent> got = new ArrayList<>();
        openai.consume(Ctx.background(), sse(lines), got::add);
        return finishOf(got);
    }

    private static String opaiChunk(String finish, String content) {
        return "{\"choices\":[{\"delta\":{\"content\":\"" + content + "\"},\"finish_reason\":"
                + (finish == null ? "null" : "\"" + finish + "\"") + "}]}";
    }

    @Test
    void openAiStopIsNatural() throws Exception {
        assertEquals(Message.FINISH_STOP, opai(opaiChunk("stop", "答完了"), "[DONE]"));
    }

    @Test
    void openAiLengthIsNotStop() throws Exception {
        assertEquals(Message.FINISH_LENGTH, opai(opaiChunk("length", "写到一半"), "[DONE]"));
    }

    @Test
    void openAiContentFilterIsRefusal() throws Exception {
        assertEquals(Message.FINISH_REFUSAL, opai(opaiChunk("content_filter", ""), "[DONE]"));
    }

    /** 没收到 [DONE] 且没有 finish_reason ⇒ 真掐流。 */
    @Test
    void openAiNoDoneNoFinishIsTruncated() throws Exception {
        assertEquals(Message.FINISH_STREAM_TRUNCATED, opai(opaiChunk(null, "现在写")));
    }

    /** SE-4 同形护栏：收到 [DONE] 但网关从不带 finish_reason ⇒ 方言，按 stop 放行。 */
    @Test
    void openAiDialectWithoutFinishReasonDegradesToStop() throws Exception {
        assertEquals(Message.FINISH_STOP, opai(opaiChunk(null, "答完了"), "[DONE]"));
    }

    /**
     * SE-3：参数被腰斩时不得发出可执行调用（否则"编辑成功但内容被截断"会静默改坏文件）。
     */
    @Test
    void truncatedToolArgsAreDropped() throws Exception {
        List<LlmEvent> got = new ArrayList<>();
        // arguments 本身是残 JSON，但整个 chunk 必须是合法 JSON（否则 consume 会连整行丢弃，测试假通过）
        String chunk = toolChunk("edit_file", "{\"new_text\":\"被切断");
        openai.consume(Ctx.background(), sse(chunk), got::add);
        assertTrue(got.stream().noneMatch(e -> e instanceof LlmEvent.ToolCallReady),
                "残缺参数不应变成 ToolCallReady");
        assertEquals(Message.FINISH_STREAM_TRUNCATED, finishOf(got));
    }

    /** 参数完整但没带 finish_reason（网关方言）⇒ 仍要执行，不能丢掉这次调用。 */
    @Test
    void completeArgsSurviveMissingFinishReason() throws Exception {
        List<LlmEvent> got = new ArrayList<>();
        openai.consume(Ctx.background(), sse(toolChunk("read_file", "{\"path\":\"a.txt\"}")), got::add);
        assertTrue(got.stream().anyMatch(e -> e instanceof LlmEvent.ToolCallReady),
                "完整参数必须照发，否则白丢一次调用");
    }

    /**
     * 用 Jackson 构造 chunk（而不是手拼字符串）：测试里手写的嵌套转义极易把括号顺序写错，
     * 而 {@code consume} 对非法 JSON 行是 {@code catch(ignore) continue} 静默丢弃——
     * 错了也只表现为"事件没收集到"，容易被误读为被测逻辑生效（本测试写时就踩过）。
     */
    private static String toolChunk(String name, String arguments) {
        com.fasterxml.jackson.databind.ObjectMapper m = new com.fasterxml.jackson.databind.ObjectMapper();
        var root = m.createObjectNode();
        var choices = root.putArray("choices");
        var choice = choices.addObject();
        var delta = choice.putObject("delta");
        var tc = delta.putArray("tool_calls").addObject();
        tc.put("index", 0);
        tc.put("id", "c1");
        tc.putObject("function").put("name", name).put("arguments", arguments);
        choice.putNull("finish_reason");
        String s = root.toString();
        // 哨兵：fixture 自身必须可解析，否则下面的断言全都是假通过
        assertDoesNotThrow(() -> m.readTree(s), "tool chunk 自身非法 JSON，consume 会静默丢行");
        return s;
    }
}
