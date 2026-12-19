package dev.harnessj.engine;

import dev.harnessj.common.InjectionEvent;
import dev.harnessj.ctx.Ctx;
import dev.harnessj.event.EventBus;
import dev.harnessj.llm.MockLlmClient;
import dev.harnessj.permission.ApprovalManager;
import dev.harnessj.permission.DefaultPermissionEngine;
import dev.harnessj.permission.RuleSet;
import dev.harnessj.schema.LlmEvent;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.ModelLimit;
import dev.harnessj.schema.Part;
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
 * 引擎注入的「可辨识 + 可审计」端到端验证。
 *
 * <p>这三件事必须一起成立，缺一即回到旧病灶：
 * ① 引擎文案与工具原文<b>分列</b>（origin 可判别，工具原文字节级原样）；
 * ② 引擎自造的 observation（拦停/拒绝）不得谎报为工具输出；
 * ③ 每条注入都在 event 表留下 {@code injection} 行，使"引擎在本会话写过什么"可查询。
 */
class InjectionProvenanceTest {

    @TempDir
    Path dir;

    private static final String FAILING = "{\"command\":\"ls /definitely-no-such-path-xyz\"}";

    private AgentEngine engine(MockLlmClient mock, SessionStore store) {
        EventBus bus = new EventBus();
        ToolRegistry reg = new ToolRegistry(new Truncate(dir.resolve(".harness")));
        reg.register(new BashTool());
        EngineConfig cfg = new EngineConfig("mock", new ModelLimit(200_000, 0, 8_000), dir,
                false, false, 0, 5_000L, false);
        return new AgentEngine(mock, reg, store,
                new DefaultPermissionEngine(RuleSet.yolo()), new ApprovalManager(bus), bus, cfg);
    }

    private SessionStore newStore() {
        SessionStore store = new InMemorySessionStore();
        store.create("s1", dir.toString(), "mock");
        return store;
    }

    /** ① 工具失败时，排障提示与工具原文分列落库，并留下 injection 事件。 */
    @Test
    void recoveryHint_isSeparatePartAndRecorded() {
        SessionStore store = newStore();
        MockLlmClient mock = new MockLlmClient()
                .then(new LlmEvent.ToolCallReady("c1", "bash", FAILING),
                        new LlmEvent.Finish(Message.FINISH_TOOL_CALLS, new Message.Usage(5, 2, 0, 0, 0)))
                .then(new LlmEvent.TextStart(), new LlmEvent.TextDelta("收口"), new LlmEvent.TextEnd(),
                        new LlmEvent.Finish(Message.FINISH_STOP, new Message.Usage(6, 1, 0, 0, 0)));

        engine(mock, store).run(Ctx.background(), "s1", "列个目录");

        Message obs = store.messages("s1").stream()
                .filter(m -> m.isObservation() && "c1".equals(m.toolCallId()))
                .findFirst().orElseThrow(() -> new AssertionError("应有 c1 的 observation"));

        // 分列：工具原文一段 + 引擎提示一段
        List<Part> texts = obs.parts().stream().filter(p -> p instanceof Part.Text).toList();
        assertEquals(2, texts.size(), "工具原文与引擎提示必须分列两个 part，实际=" + obs.parts());
        Part.Text raw = (Part.Text) texts.get(0);
        Part.Text hint = (Part.Text) texts.get(1);
        assertEquals(Part.Origin.TOOL, raw.origin());
        assertEquals(Part.Origin.ENGINE, hint.origin());
        assertFalse(raw.text().contains("harness-j"),
                "工具原文必须字节级原样，不得被拼进引擎文案：" + raw.text());
        assertTrue(hint.text().contains("排障") || hint.text().length() > 0);

        // 记账
        List<String> ev = store.recentEventPayloads("s1", InjectionEvent.TYPE, 10);
        assertTrue(ev.stream().anyMatch(p -> p.contains("\"kind\":\"recovery\"")),
                "recovery 注入必须落 injection 事件，实际=" + ev);
        assertTrue(ev.stream().allMatch(p -> p.contains("\"targetMessageId\":\"" + obs.id() + "\"")
                        || !p.contains("\"recovery\"")),
                "事件的 targetMessageId 要能与 message 表双向对账，实际=" + ev);
    }

    /** ② 连续同目标失败：reminder 与 doom 拦停都落库、都记账，且都不冒充工具输出/真人轮。 */
    @Test
    void repeatedStalls_areEngineAuthored_andRecorded() {
        SessionStore store = newStore();
        // 同一命令连打 5 轮（同参数+同输出 ⇒ DoomTracker 触线；同指纹连续失败 ⇒ reminder）
        MockLlmClient mock = new MockLlmClient();
        for (int i = 0; i < 5; i++) {
            mock = mock.then(new LlmEvent.ToolCallReady("c" + i, "bash", FAILING),
                    new LlmEvent.Finish(Message.FINISH_TOOL_CALLS, new Message.Usage(5, 2, 0, 0, 0)));
        }
        mock = mock.then(new LlmEvent.TextStart(), new LlmEvent.TextDelta("结束"), new LlmEvent.TextEnd(),
                new LlmEvent.Finish(Message.FINISH_STOP, new Message.Usage(6, 1, 0, 0, 0)));

        engine(mock, store).run(Ctx.background(), "s1", "反复试同一个不存在的目录");

        List<Message> hist = store.messages("s1");

        // reminder：独立 USER 消息，标 ENGINE，且不占"真人轮"名额
        Message reminder = hist.stream()
                .filter(m -> m.role() == Message.Role.USER && !m.isObservation())
                .filter(m -> m.isEngineAuthored())
                .findFirst().orElse(null);
        assertNotNull(reminder, "连续同目标失败应注入防死循环提醒（且标为 ENGINE）");
        assertFalse(reminder.isHumanTurn(), "提醒不得算作真人轮，否则会把用户最新一句挤进摘要区");

        // 拦停：引擎自造的 observation 必须标 ENGINE，不能混进工具输出
        Message stalled = hist.stream()
                .filter(Message::isObservation)
                .filter(Message::isEngineAuthored)
                .findFirst().orElse(null);
        assertNotNull(stalled, "空转拦停文本是引擎造的，应可通过 origin 识别");
        assertTrue(stalled.text().contains("ERR_DOOM_LOOP"), "拦停文案应可见，实际=" + stalled.text());

        List<String> ev = store.recentEventPayloads("s1", InjectionEvent.TYPE, 20);
        assertTrue(ev.stream().anyMatch(p -> p.contains("\"kind\":\"reminder:doom_loop\"")),
                "reminder 必须记账，实际=" + ev);
        assertTrue(ev.stream().anyMatch(p -> p.contains("\"kind\":\"doom_stall\"")),
                "拦停必须记账，实际=" + ev);
    }

    /**
     * ④ `doom_loop=allow`（grant_row 里一条 {@code doom_loop|*} 即可造成）时：拦停被跳过、
     * 提醒照常注入、且**整条路径不抛异常**。
     *
     * <p>这条同时是给"防护静默空转"上的回归闸：本机实测 grant_row 有
     * {@code doom_loop|*}，导致空转拦停长期一次都没生效，而日志里连一条线索都没有。
     * 现在该分支会打 warn（首条）并把跳过次数写进 trace；本测试保证它至少**被执行到且不抛**——
     * 抛了会被工具层 try/catch 咽掉，表现成"warn 怎么没出现"，所以只断言日志不够，要断言行为。
     */
    @Test
    void doomLoopAllowedByGrant_skipsStall_butKeepsReminders() {
        SessionStore store = newStore();
        MockLlmClient mock = new MockLlmClient();
        for (int i = 0; i < 5; i++) {
            mock = mock.then(new LlmEvent.ToolCallReady("g" + i, "bash", FAILING),
                    new LlmEvent.Finish(Message.FINISH_TOOL_CALLS, new Message.Usage(5, 2, 0, 0, 0)));
        }
        mock = mock.then(new LlmEvent.TextStart(), new LlmEvent.TextDelta("收口"), new LlmEvent.TextEnd(),
                new LlmEvent.Finish(Message.FINISH_STOP, new Message.Usage(6, 1, 0, 0, 0)));

        EventBus bus = new EventBus();
        ToolRegistry reg = new ToolRegistry(new Truncate(dir.resolve(".harness")));
        reg.register(new BashTool());
        EngineConfig cfg = new EngineConfig("mock", new ModelLimit(200_000, 192_000, 8_000), dir,
                false, false, 0, 5_000L, false);
        // 复刻运行时：grant_row 载入的 doom_loop|* → explicitAction 返回 ALLOW
        // 必须显式给类型参数，否则 new String[]{...} 会被当成变长参数展开成 List<String>
        AgentEngine engine = new AgentEngine(mock, reg, store,
                new DefaultPermissionEngine(RuleSet.yolo(),
                        java.util.Arrays.<String[]>asList(new String[]{"doom_loop", "*"}), null),
                new ApprovalManager(bus), bus, cfg);

        AgentEngine.RunResult r = engine.run(Ctx.background(), "s1", "反复跑同一条失败命令");
        assertEquals("natural", r.stopReason(), "放开拦停后应自然结束（不该被 blocked 打断）");

        List<Message> hist = store.messages("s1");
        boolean stalledSeen = hist.stream().anyMatch(m -> m.isObservation() && m.isEngineAuthored()
                && m.text().contains("ERR_DOOM_LOOP"));
        assertFalse(stalledSeen, "doom_loop=allow 时不应产生拦停文本");

        // 提醒必须仍然发出：跳过拦停 ≠ 关闭防呆，否则整条链路彻底无声
        assertTrue(hist.stream().anyMatch(m -> m.role() == Message.Role.USER && !m.isObservation()
                        && m.isEngineAuthored()),
                "拦停被配置放开时，防死循环提醒仍应注入（否则模型和用户都收不到任何信号）");

        List<String> ev = store.recentEventPayloads("s1", InjectionEvent.TYPE, 30);
        assertTrue(ev.stream().anyMatch(p -> p.contains("\"kind\":\"reminder:doom_loop\"")),
                "reminder 应记账，实际=" + ev);
        assertTrue(ev.stream().noneMatch(p -> p.contains("\"kind\":\"doom_stall\"")),
                "doom_stall 不该出现（拦停确实被跳过），实际=" + ev);
    }

    /** ③ 没有引擎文案时不得凭空多出一个 part（与旧行为逐字节等价）。 */
    @Test
    void successfulTool_hasSingleToolOriginPart_andNoInjectionEvent() {
        SessionStore store = newStore();
        MockLlmClient mock = new MockLlmClient()
                .then(new LlmEvent.ToolCallReady("ok1", "bash", "{\"command\":\"echo hi\"}"),
                        new LlmEvent.Finish(Message.FINISH_TOOL_CALLS, new Message.Usage(5, 2, 0, 0, 0)))
                .then(new LlmEvent.TextStart(), new LlmEvent.TextDelta("好"), new LlmEvent.TextEnd(),
                        new LlmEvent.Finish(Message.FINISH_STOP, new Message.Usage(6, 1, 0, 0, 0)));

        engine(mock, store).run(Ctx.background(), "s1", "打个招呼");

        Message obs = store.messages("s1").stream()
                .filter(m -> m.isObservation() && "ok1".equals(m.toolCallId()))
                .findFirst().orElseThrow();
        assertEquals(1, obs.parts().size(), "成功且无提示时应只有一个 part");
        assertEquals(Part.Origin.TOOL, ((Part.Text) obs.parts().get(0)).origin());
        assertTrue(store.recentEventPayloads("s1", InjectionEvent.TYPE, 10).isEmpty(),
                "没注入就不该有 injection 事件");
    }
}
