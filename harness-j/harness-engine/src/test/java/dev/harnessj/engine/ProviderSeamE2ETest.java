package dev.harnessj.engine;

import com.sun.net.httpserver.HttpServer;
import dev.harnessj.ctx.Ctx;
import dev.harnessj.event.EventBus;
import dev.harnessj.llm.provider.AnthropicClient;
import dev.harnessj.permission.ApprovalManager;
import dev.harnessj.permission.DefaultPermissionEngine;
import dev.harnessj.permission.RuleSet;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.ModelLimit;
import dev.harnessj.store.InMemorySessionStore;
import dev.harnessj.store.SessionStore;
import dev.harnessj.tool.ToolRegistry;
import dev.harnessj.tool.Truncate;
import dev.harnessj.tool.builtin.BashTool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P0 的端到端验收：真实 SSE 字节流 → AnthropicClient.parseSse → 引擎收口判据 → 落库/补发。
 *
 * <p>为什么还要这个测试：P0-1A 的分层单测用 mock 直接吐 {@code LlmEvent.Finish}，等于<b>跳过了
 * provider 的解析段</b>；而 1A/1B 之间恰恰隔着那条接缝 —— 历史上 provider 报的收口值就是在
 * {@code case LlmEvent.Finish} 里被丢掉、由引擎按"有没有工具"重新盖章的。分层单测抓不到
 * "两边各自正确、接缝仍断"这种错，所以这里起一个真 HTTP 假服务端，走完整 socket 路径。
 *
 * <p>覆盖四个线上取值：{@code max_tokens}（截断→补发）、裸 EOF（掐流→补发→超限显式收口）、
 * {@code end_turn}（终态、不得误补发）、{@code pause_turn}（thinking 暂停，降级为 stop 放行）。
 */
class ProviderSeamE2ETest {

    @TempDir
    Path dir;

    private HttpServer server;
    private final List<String> scripts = new ArrayList<>();
    private final AtomicInteger reqCount = new AtomicInteger();

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/messages", ex -> {
            ex.getRequestBody().readAllBytes();
            int i = Math.min(reqCount.getAndIncrement(), scripts.size() - 1);
            byte[] out = scripts.get(i).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "text/event-stream");
            ex.sendResponseHeaders(200, out.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(out);
            }
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    private AgentEngine engine(SessionStore store) {
        ToolRegistry reg = new ToolRegistry(new Truncate(dir.resolve(".harness")));
        reg.register(new BashTool());
        EngineConfig cfg = new EngineConfig("claude-e2e", new ModelLimit(200_000, 0, 8_000), dir,
                false, false, 0, 5_000L, false);
        AnthropicClient client = new AnthropicClient(
                "http://127.0.0.1:" + server.getAddress().getPort(), "test-key");
        EventBus bus = new EventBus();
        return new AgentEngine(client, reg, store, new DefaultPermissionEngine(RuleSet.yolo()),
                new ApprovalManager(bus), bus, cfg);
    }

    // ------------------------------------------------------------- SSE 脚本构造

    private static String ev(String json) {
        return "data: " + json + "\n\n";
    }

    /** 完整一轮：文本 + message_delta(stop_reason) + message_stop。 */
    private static String sseText(String text, String stopReason) {
        StringBuilder sb = new StringBuilder();
        sb.append(ev("{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":100,\"output_tokens\":1}}}"));
        sb.append(ev("{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\"}}"));
        sb.append(ev("{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\""
                + text + "\"}}"));
        sb.append(ev("{\"type\":\"content_block_stop\",\"index\":0}"));
        if (stopReason != null) {
            sb.append(ev("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"" + stopReason
                    + "\"},\"usage\":{\"output_tokens\":120}}"));
        }
        sb.append(ev("{\"type\":\"message_stop\"}"));
        return sb.toString();
    }

    /** 掐流：有文本，但既无 message_delta 也无 message_stop（HTTP 层正常结束，SSE 层没走完）。 */
    private static String sseCutMidStream(String text) {
        return ev("{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":100,\"output_tokens\":1}}}")
                + ev("{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\"}}")
                + ev("{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\""
                        + text + "\"}}");
    }

    private static List<String> assistantFinishes(SessionStore store, String sid) {
        List<String> out = new ArrayList<>();
        for (Message m : store.messages(sid)) {
            if (m.role() == Message.Role.ASSISTANT) out.add(m.finishReason());
        }
        return out;
    }

    // ------------------------------------------------------------------- 用例

    /** 真 SSE 回 max_tokens ⇒ 库里必须是 length，并触发有界补发，最终 natural（第二次答完了）。 */
    @Test
    void realMaxTokensReachesEngineAndResumes() {
        scripts.add(sseText("写到一半被切断", "max_tokens"));
        scripts.add(sseText("剩余部分补完了。", "end_turn"));
        SessionStore store = new InMemorySessionStore();
        store.create("s-e2e-len", dir.toString(), "claude");

        AgentEngine.RunResult r = engine(store).run(Ctx.background(), "s-e2e-len", "写个长文档");

        List<String> fins = assistantFinishes(store, "s-e2e-len");
        assertTrue(fins.contains(Message.FINISH_LENGTH),
                "真实 SSE 的 max_tokens 必须原样入库（旧行为会被改成 stop）：" + fins);
        assertEquals(2, reqCount.get(), "length 非终态 ⇒ 应补发一轮");
        assertEquals("natural", r.stopReason());
        // 留痕：finish 事件带 provider 原值，这是事后归因唯一凭据
        List<String> evts = store.recentEventPayloads("s-e2e-len", "finish", 10);
        assertEquals(2, evts.size(), "每步都要落 finish 事件：" + evts);
        assertTrue(evts.get(0).contains("\"providerFinish\":\"length\""), evts.get(0));
        assertTrue(evts.get(0).contains("\"finish\":\"length\""), evts.get(0));
    }

    /** 真掐流：一直截断 ⇒ 补发封顶后必须显式收口 truncated:stream-truncated，不能一路烧到 safety_cap。 */
    @Test
    void realStreamCutIsBoundedAndExplicit() {
        scripts.add(sseCutMidStream("预告了下一步却没调工具"));   // 之后每次都用同一条（index 越界取末尾）
        SessionStore store = new InMemorySessionStore();
        store.create("s-e2e-cut", dir.toString(), "claude");

        AgentEngine.RunResult r = engine(store).run(Ctx.background(), "s-e2e-cut", "继续验证");

        assertEquals("truncated:stream-truncated", r.stopReason(),
                "掐流收口必须可区分于 natural，实际=" + r.stopReason());
        assertEquals(3, reqCount.get(), "首次 1 + 补发 2 封顶（DEF_TRUNCATION_RESUME_LIMIT）");
        List<String> fins = assistantFinishes(store, "s-e2e-cut");
        assertTrue(fins.stream().allMatch(Message.FINISH_STREAM_TRUNCATED::equals),
                "三条都应是 stream-truncated，绝不能被盖成 stop：" + fins);
        assertFalse(store.recentEventPayloads("s-e2e-cut", "truncation_giveup", 5).isEmpty());
    }

    /** 正常 end_turn ⇒ 一轮收工，不得因新判据误补发（否则每个会话白跑一轮、双核机上尤其贵）。 */
    @Test
    void realEndTurnDoesNotResume() {
        scripts.add(sseText("这就是完整答案。", "end_turn"));
        SessionStore store = new InMemorySessionStore();
        store.create("s-e2e-ok", dir.toString(), "claude");

        AgentEngine.RunResult r = engine(store).run(Ctx.background(), "s-e2e-ok", "问个问题");

        assertEquals("natural", r.stopReason());
        assertEquals(1, reqCount.get(), "end_turn 绝不该补发");
        assertTrue(store.recentEventPayloads("s-e2e-ok", "truncation_resume", 5).isEmpty());
        assertEquals(List.of(Message.FINISH_STOP), assistantFinishes(store, "s-e2e-ok"));
    }

    /** pause_turn（thinking 暂停）此前被并成"正常结束"，现在必须显式降级放行、不触发补发。 */
    @Test
    void pauseTurnDegradesToStopWithoutResume() {
        scripts.add(sseText("思考段落被暂停。", "pause_turn"));
        SessionStore store = new InMemorySessionStore();
        store.create("s-e2e-pause", dir.toString(), "claude");

        AgentEngine.RunResult r = engine(store).run(Ctx.background(), "s-e2e-pause", "想想");

        assertEquals(1, reqCount.get(), "pause_turn 不该被误判成截断而补发");
        assertEquals(List.of(Message.FINISH_STOP), assistantFinishes(store, "s-e2e-pause"));
    }

    /**
     * tool_use 块<b>未闭合</b>（缺 content_block_stop）+ stop_reason=max_tokens。
     *
     * <p>这是在实测实现时的一句断言：「SE-3 的残参风险不在 Anthropic 侧 —— 它的
     * {@code ToolCallReady} 只在 content_block_stop 才发」。若该断言为假，半截 args 会被
     * 当成真调用执行（{@code edit_file} 参数腰斩 = 静默写坏文件并回报成功）。
     * 因此这里既断言收口，也断言"没有调用被执行"。
     */
    @Test
    void unclosedToolBlockExecutesNothingAndIsNotStop() {
        StringBuilder sb = new StringBuilder();
        sb.append(ev("{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":100,\"output_tokens\":1}}}"));
        sb.append(ev("{\"type\":\"content_block_start\",\"index\":0,"
                + "\"content_block\":{\"type\":\"tool_use\",\"id\":\"tu1\",\"name\":\"edit_file\"}}"));
        // 参数只吐了一半就没了（没有 content_block_stop）
        sb.append(ev("{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\","
                + "\"partial_json\":\"{\\\"new_text\\\":\\\"被腰斩\"}}"));
        sb.append(ev("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"max_tokens\"},"
                + "\"usage\":{\"output_tokens\":8000}}"));
        sb.append(ev("{\"type\":\"message_stop\"}"));
        scripts.add(sb.toString());
        scripts.add(sseText("重发后写完了。", "end_turn"));
        SessionStore store = new InMemorySessionStore();
        store.create("s-e2e-partial", dir.toString(), "claude");

        AgentEngine.RunResult r = engine(store).run(Ctx.background(), "s-e2e-partial", "改个文件");

        List<String> fins = assistantFinishes(store, "s-e2e-partial");
        assertEquals(2, fins.size(), "首次截断 + 补发一轮：" + fins);
        // 只有<b>第一条</b>必须是 length —— 第二条是补发后正常 end_turn 的 stop，那才是期望行为。
        assertEquals(Message.FINISH_LENGTH, fins.get(0),
                "max_tokens 必须原样入库为 length（旧行为会被盖成 stop）：" + fins);
        // 核心安全断言：没有任何 tool 落到执行态（即没产生 observation）
        long observations = store.messages("s-e2e-partial").stream()
                .filter(Message::isObservation).count();
        assertEquals(0, observations,
                "未闭合的 tool_use 不得被执行——否则半截 new_text 会真写进文件并回报成功");
        assertEquals("natural", r.stopReason(), "补发后第二轮正常答完");
    }

    /**
     * §7.2 记录的加固项落地验证：截断检测必须能看到<b>空壳</b>那一条。
     *
     * <p>{@code HistoryFlattener:75} 会把「无 tool + 文本空 + 无 reasoning」的 assistant 当空壳丢弃。
     * 若截断正好发生在吐出任何字符之前，走视图的闸口就命中不到 → {@code truncationResumes} 不增长
     * → 一路重发到 safety_cap（每轮最多 32000 output tokens），"有界"承诺落空。
     * 本测试专门造这个形状：首步即掐流、零文本、零工具。
     */
    @Test
    void silentStreamCutIsStillBounded() {
        // 只有 message_start 就 EOF：没有任何 content_block、没有文本、没有 delta
        scripts.add(ev("{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":100,\"output_tokens\":0}}}"));
        SessionStore store = new InMemorySessionStore();
        store.create("s-e2e-empty", dir.toString(), "claude");

        AgentEngine.RunResult r = engine(store).run(Ctx.background(), "s-e2e-empty", "什么也没吐");

        assertEquals(3, reqCount.get(),
                "空壳截断同样必须封顶（1 首次 + 2 补发）；若为更大值说明闸口看不见空壳、在有界外空转");
        assertEquals("truncated:stream-truncated", r.stopReason());
    }

    /**
     * 打穿路径 ②：先正常跑过 tool-calls，再遇零输出掐流。
     *
     * <p>此时空壳 assistant 被视图丢掉，{@code last(history, ASSISTANT)} 回到的竟是<b>更早那条
     * tool-calls</b> —— 若判据只看视图，{@code isTruncatedFinish("tool-calls")} 为 false，
     * 分支整个跳过，{@code truncationResumes} 不增长 → 依旧一路重发到 safety_cap。
     * 这条测试就是证明「必须用本 run 的权威收口值兜底」而非「改改 HistoryFlattener 就够」。
     */
    @Test
    void silentCutAfterToolTurnIsStillBounded() {
        scripts.add(sseTextWithToolCall());               // 第 1 步：正常出工具（会被执行）
        scripts.add(ev("{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":10,\"output_tokens\":0}}}"));
        SessionStore store = new InMemorySessionStore();
        store.create("s-e2e-after", dir.toString(), "claude");

        AgentEngine.RunResult r = engine(store).run(Ctx.background(), "s-e2e-after", "跑一步再被掐");

        // 请求数算术：1（正常工具轮，不占补发额度）+ 1（首次截断）+ 2（补发封顶）= 4。
        // 真正的判据是"有界"：判据若退回只看视图，那条 tool-calls 会盖掉截断信号，
        // 实测一路跑到 safety_cap（5000 次请求 / 20 余秒），而不是 4。
        assertEquals(4, reqCount.get(),
                "补发必须封顶；远大于 4 即说明视图里更早的 tool-calls 把截断信号盖掉了");
        assertEquals("truncated:stream-truncated", r.stopReason());
        assertEquals(2, store.recentEventPayloads("s-e2e-after", "truncation_resume", 5).size(),
                "两次补发都要留痕");
    }

    /** 一条含 tool_use 块的正常收尾脚本（bash echo，无副作用）。 */
    private static String sseTextWithToolCall() {
        return ev("{\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":100,\"output_tokens\":1}}}")
                + ev("{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\","
                        + "\"id\":\"tu9\",\"name\":\"bash\"}}")
                + ev("{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"input_json_delta\","
                        + "\"partial_json\":\"{\\\"command\\\":\\\"echo hi\\\"}\"}}")
                + ev("{\"type\":\"content_block_stop\",\"index\":0}")
                + ev("{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},"
                        + "\"usage\":{\"output_tokens\":40}}")
                + ev("{\"type\":\"message_stop\"}");
    }

    /** 网关方言：走到 message_stop 却不带 stop_reason ⇒ 内容完整，按 stop 放行（SE-4）。 */
    @Test
    void dialectWithoutStopReasonPassesAsStop() {
        scripts.add(sseText("网关没回 stop_reason 但内容是全的。", null));
        SessionStore store = new InMemorySessionStore();
        store.create("s-e2e-dialect", dir.toString(), "claude");

        AgentEngine.RunResult r = engine(store).run(Ctx.background(), "s-e2e-dialect", "问");

        assertEquals(1, reqCount.get(), "方言缺字段就判非终态 ⇒ 每轮白多跑一次并烧钱");
        assertEquals("natural", r.stopReason());
        assertEquals(List.of(Message.FINISH_STOP), assistantFinishes(store, "s-e2e-dialect"));
    }
}
