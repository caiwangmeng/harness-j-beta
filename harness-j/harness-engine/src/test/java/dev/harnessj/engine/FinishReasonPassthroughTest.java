package dev.harnessj.engine;

import dev.harnessj.ctx.Ctx;
import dev.harnessj.event.EventBus;
import dev.harnessj.llm.MockLlmClient;
import dev.harnessj.permission.ApprovalManager;
import dev.harnessj.permission.DefaultPermissionEngine;
import dev.harnessj.permission.RuleSet;
import dev.harnessj.schema.LlmEvent;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.ModelLimit;
import dev.harnessj.store.InMemorySessionStore;
import dev.harnessj.store.SessionStore;
import dev.harnessj.tool.ToolRegistry;
import dev.harnessj.tool.Truncate;
import dev.harnessj.tool.builtin.BashTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 收口透传与有界补发（P0-1B）。
 *
 * <p>旧行为：{@code AgentEngine} 自己按「本步有没有出工具」盖章
 * （{@code calls.isEmpty() ? FINISH_STOP : FINISH_TOOL_CALLS}），provider 报的收口值被整个丢弃
 * （{@code case Finish f} 只读 usage）。于是"模型真说完 / 被 max_tokens 截断 / SSE 掐流 /
 * 冒号收尾却没调工具"四种情况一律记 natural —— 事后完全无法归因，用户只能反复发"继续"。
 *
 * <p>本测试钉三件事：① provider 的收口值必须透传进库；② 非终态收口触发<b>有界</b>补发
 * （不封顶就会一路重发整个请求到 safety cap 烧钱）；③ provider 没发 Finish 时行为与改动前等价
 * （mock/旧脚本兼容）。
 */
class FinishReasonPassthroughTest {

    @TempDir
    Path dir;

    private AgentEngine newEngine(MockLlmClient mock, EventBus bus, SessionStore store) {
        ToolRegistry reg = new ToolRegistry(new Truncate(dir.resolve(".harness")));
        reg.register(new BashTool());
        EngineConfig cfg = new EngineConfig("mock", new ModelLimit(200_000, 0, 8_000), dir,
                false, false, 0, 5_000L, false);
        return new AgentEngine(mock, reg, store, new DefaultPermissionEngine(RuleSet.yolo()),
                new ApprovalManager(bus), bus, cfg);
    }

    private static Message.Usage u(int out) {
        return new Message.Usage(5, out, 0, 100, 0);
    }

    private static String lastAssistantFinish(SessionStore store, String sid) {
        List<Message> h = store.messages(sid);
        for (int i = h.size() - 1; i >= 0; i--) {
            if (h.get(i).role() == Message.Role.ASSISTANT) return h.get(i).finishReason();
        }
        return null;
    }

    /** provider 报 length ⇒ 库里那条 assistant 必须是 length，不能被子覆盖成 stop。 */
    @Test
    void providerLengthReachesStoredMessage() {
        EventBus bus = new EventBus();
        SessionStore store = new InMemorySessionStore();
        store.create("s-len", dir.toString(), "mock");
        MockLlmClient mock = new MockLlmClient()
                .then(new LlmEvent.TextStart(), new LlmEvent.TextDelta("现在写 liveness()："),
                        new LlmEvent.TextEnd(), new LlmEvent.Finish(Message.FINISH_LENGTH, u(32000)))
                .then(new LlmEvent.TextStart(), new LlmEvent.TextDelta("补完了"),
                        new LlmEvent.TextEnd(), new LlmEvent.Finish(Message.FINISH_STOP, u(50)));

        AgentEngine.RunResult r = newEngine(mock, bus, store).run(Ctx.background(), "s-len", "实现看门狗");

        // length 是非终态 ⇒ 补发一轮（turns 至少 2），且补发成功后按 natural 收口
        assertTrue(r.turns() >= 2, "截断收口应自动补发，实际 turns=" + r.turns());
        assertEquals("natural", r.stopReason());
        // 关键断言：中间那条 length 没被改写成 stop
        List<Message> hist = store.messages("s-len");
        assertTrue(hist.stream().anyMatch(m -> Message.FINISH_LENGTH.equals(m.finishReason())),
                "length 必须原样入库，否则与旧行为无异；实际=" + hist.stream()
                        .filter(m -> m.role() == Message.Role.ASSISTANT)
                        .map(Message::finishReason).toList());
    }

    /** 补发封顶：一直截断时不得无限重发，超限按 truncated:<收口值> 收口（SE-1）。 */
    @Test
    void truncationResumeIsBounded() {
        EventBus bus = new EventBus();
        SessionStore store = new InMemorySessionStore();
        store.create("s-cap", dir.toString(), "mock");
        // 常驻脚本：每一轮都回 length，模拟"怎么续都写不完"
        MockLlmClient mock = new MockLlmClient().alwaysFn(req -> List.of(
                new LlmEvent.TextDelta("还是被切断"),
                new LlmEvent.Finish(Message.FINISH_LENGTH, u(32000))));

        AgentEngine.RunResult r = newEngine(mock, bus, store).run(Ctx.background(), "s-cap", "写个大文件");

        assertTrue(r.stopReason().startsWith("truncated:"),
                "超限应显式按截断收口，实际=" + r.stopReason());
        // 上限 2 ⇒ 真实轮次 = 首次 1 + 补发 2 = 3，绝不可能跑到 safety_cap
        assertEquals(3, r.turns(),
                "补发次数必须封顶（EngineDefaults.DEF_TRUNCATION_RESUME_LIMIT=2），实际 turns=" + r.turns());
        List<String> evts = store.recentEventPayloads("s-cap", "truncation_resume", 10);
        assertEquals(2, evts.size(), "每次补发都要留痕，实际=" + evts);
        assertFalse(store.recentEventPayloads("s-cap", "truncation_giveup", 5).isEmpty(),
                "放弃时必须落 giveup 事件");
    }

    /** provider 没发 Finish（老 mock 脚本缺尾）⇒ 回落"有没有工具"，与改动前逐字节等价。 */
    @Test
    void missingFinishEventKeepsLegacyBehaviour() {
        EventBus bus = new EventBus();
        SessionStore store = new InMemorySessionStore();
        store.create("s-legacy", dir.toString(), "mock");
        MockLlmClient mock = new MockLlmClient()
                // 只发文本事件，不发 Finish
                .thenFn(req -> List.of(new LlmEvent.TextDelta("纯文本答完了")));

        AgentEngine.RunResult r = newEngine(mock, bus, store).run(Ctx.background(), "s-legacy", "问个问题");

        assertEquals("natural", r.stopReason(), "无 Finish 时必须按旧判据收口，实际=" + r.stopReason());
        assertEquals(1, r.turns(), "无 Finish 时不得触发补发");
    }

    /** 正常 end_turn 不得被误判为截断（否则每个会话都白跑一轮，双核机器上尤其贵）。 */
    @Test
    void plainEndTurnDoesNotTriggerResume() {
        EventBus bus = new EventBus();
        SessionStore store = new InMemorySessionStore();
        store.create("s-ok", dir.toString(), "mock");
        MockLlmClient mock = new MockLlmClient()
                .then(new LlmEvent.TextStart(), new LlmEvent.TextDelta("结论如下。"),
                        new LlmEvent.TextEnd(), new LlmEvent.Finish(Message.FINISH_STOP, u(80)));

        AgentEngine.RunResult r = newEngine(mock, bus, store).run(Ctx.background(), "s-ok", "答一下");

        assertEquals("natural", r.stopReason());
        assertEquals(1, r.turns(), "正常 end_turn 绝不该补发");
        assertTrue(store.recentEventPayloads("s-ok", "truncation_resume", 5).isEmpty());
    }

    /** 每步收口都要落 finish 事件（含正常值）——这是事后归因的唯一凭据。 */
    @Test
    void everyStepRecordsFinishEvent() {
        EventBus bus = new EventBus();
        SessionStore store = new InMemorySessionStore();
        store.create("s-evt", dir.toString(), "mock");
        MockLlmClient mock = new MockLlmClient()
                .then(new LlmEvent.ToolCallReady("b1", "bash", "{\"command\":\"echo ok\"}"),
                        new LlmEvent.Finish(Message.FINISH_TOOL_CALLS, u(20)))
                .then(new LlmEvent.TextDelta("跑完了"),
                        new LlmEvent.Finish(Message.FINISH_STOP, u(10)));

        newEngine(mock, bus, store).run(Ctx.background(), "s-evt", "跑个命令");

        List<String> evts = store.recentEventPayloads("s-evt", "finish", 10);
        assertEquals(2, evts.size(), "每步一条 finish 事件，实际=" + evts);
        assertTrue(evts.get(0).contains("\"finish\":\"tool-calls\""), evts.get(0));
        assertTrue(evts.get(1).contains("\"finish\":\"stop\""), evts.get(1));
        assertTrue(evts.get(0).contains("\"toolCalls\":1"), "工具数要留痕便于对齐现场：" + evts.get(0));
    }

    /** refusal 算终态：重试还是拒绝，不能白烧一轮。 */
    @Test
    void refusalIsTerminalNoResume() {
        EventBus bus = new EventBus();
        SessionStore store = new InMemorySessionStore();
        store.create("s-ref", dir.toString(), "mock");
        MockLlmClient mock = new MockLlmClient()
                .then(new LlmEvent.TextDelta("抱歉，这个话题我不能回答。"),
                        new LlmEvent.Finish(Message.FINISH_REFUSAL, u(5)));

        AgentEngine.RunResult r = newEngine(mock, bus, store).run(Ctx.background(), "s-ref", "问个敏感问题");

        assertEquals("natural", r.stopReason(), "refusal 是终态，应正常退出");
        assertEquals(1, r.turns());
        assertEquals(Message.FINISH_REFUSAL, lastAssistantFinish(store, "s-ref"));
    }
}
