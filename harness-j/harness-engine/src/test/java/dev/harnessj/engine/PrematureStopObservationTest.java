package dev.harnessj.engine;

import dev.harnessj.ctx.Ctx;
import dev.harnessj.common.EngineDefaults;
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
 * 「提前交卷」簇（观测轨 + 开关下的 nudge）：模型自回 end_turn、零工具、
 * 正文只是一句计划时，必须落一条 {@code premature_stop_detected} 事件 + 首条 WARN；
 * 仅当 {@code EngineConfig.prematureStopNudge=true} 才额外注入一条 nudge 并补发一轮。
 * 默认关，故本类默认场景等价于"只留痕、不改控制流"。
 *
 * <p>本测试守的是三条<b>会静默退化</b>的性质，不是文案：
 * <ol>
 *   <li><b>判点在 {@code !hadCalls}，不在收口事件层。</b>慢思考开着时 Phase1 规划轮
 *       同为 stop+零工具（全库 26 条这类事件里 11 条＝42% 同 turn 后又出 tool-calls），
 *       判点挪到事件层就会把规划轮误判成交卷。故这里必须造「Phase1 有正文 + Phase2 零正文」
 *       的形状，断言命中的是 Phase2 那一步的<b>真实</b>形态。</li>
 *   <li><b>开关默认关闭。</b>补发（nudge）只在 {@code EngineConfig.prematureStopNudge=true}
 *       时发生，默认关。<b>这不是"稳妥起见"，是实测逼出来的</b>：mock 脚本<b>正常结束的最后一步</b>
 *       （{@code stop} + 零工具 + 短文本 + {@code output>0}）与真实提前交卷<b>形状完全同貌</b>，
 *       {@code output==0} 只能挡脚本耗尽兜底那一种。V2 实验（无豁免真注入）打断
 *       {@code EventSequenceGoldenTest} + {@code AgentEngineLongArgsRegressionTest} +
 *       本类共 3 处；V1（加 asking/concl 语义豁免）仍打穿
 *       {@code FinishReasonPassthroughTest:160}（那条 turn2 收口 3 字符，既非征询也非结论词）。
 *       ⇒ 语义豁免不足以隔离 mock，唯一可靠手段是这个开关。</li>
 *   <li><b>观测不改轮数。</b>开关关闭时只做 appendEvent，run 的 turns / stopReason
 *       必须与改动前逐字节一致（这正是哨兵的作用：第 3 步若误改默认值，本类立刻红）。</li>
 * </ol>
 */
class PrematureStopObservationTest {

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

    private static LlmEvent finish(String f, int out) {
        return new LlmEvent.Finish(f, new Message.Usage(10, out, 0, 0, 0));
    }

    private static LlmEvent text(String s) {
        return new LlmEvent.TextDelta(s);
    }

    private List<String> events(SessionStore store, String sid, String type) {
        return store.recentEventPayloads(sid, type, 20);
    }

    /** 正例：出过工具 → 再以一句计划收尾且零工具 → 必须留痕，且<b>不影响</b>轮数与收口。 */
    @Test
    void planTailAfterToolStepIsRecordedWithoutChangingControlFlow() {
        EventBus bus = new EventBus();
        SessionStore store = new InMemorySessionStore();
        store.create("s-plan", dir.toString(), "mock");

        MockLlmClient mock = new MockLlmClient()
                .then(new LlmEvent.ToolCallReady("c1", "bash", "{\"command\":\"true\"}"),
                        finish(Message.FINISH_TOOL_CALLS, 60))
                .then(new LlmEvent.TextStart(), text("让我看一下预检/视图这一块的日志和实际会话库里的痕迹。"),
                        new LlmEvent.TextEnd(), finish(Message.FINISH_STOP, 98));

        AgentEngine.RunResult r = newEngine(mock, bus, store).run(Ctx.background(), "s-plan", "排查压缩");

        // 性质 3：纯观测，不得改变收口
        assertEquals("natural", r.stopReason(), "观测不得改写 stopReason");
        assertEquals(2, r.turns(), "观测不得追加轮次（不注入、不补发）");

        // 性质 1：命中留痕
        List<String> evts = events(store, "s-plan", "premature_stop_detected");
        assertEquals(1, evts.size(), "应且仅应留痕一次，实际=" + evts);
        String e = evts.get(0);
        assertTrue(e.contains("\"chars\":27"), "正文长度应为 Phase2 真实步的 27，实际=" + e);
        assertTrue(e.contains("\"toolSteps\":1"), "本 run 已出工具 1 步，实际=" + e);
        assertTrue(e.contains("\"asking\":false"), "非征询句，实际=" + e);
        assertTrue(e.contains("\"plan\":true"), "「让我…」应标为计划句，实际=" + e);
        assertTrue(e.contains("\"concl\":false"), "不是结论句，实际=" + e);
    }

    /**
     * 关键证伪：合法短收尾<b>不得</b>被当作计划句。
     *
     * <p>这不是假想 —— 跑 harness-engine 全量测试时，命中 6 条里有 4 条是
     * 「好」「全部完成」「父：已收到子报告」「两个大参数调用都跑完了」，
     * 全部是<b>正确的</b>收工。长度判据会把它们一律算成"提前交卷"。
     * 本测试锁住标注维度（concl/plan），使第 2 步的豁免规则有可回归的口径。
     */
    @Test
    void conclusionTailIsTaggedNotPlan() {
        EventBus bus = new EventBus();
        SessionStore store = new InMemorySessionStore();
        store.create("s-concl", dir.toString(), "mock");

        MockLlmClient mock = new MockLlmClient()
                .then(new LlmEvent.ToolCallReady("c1", "bash", "{\"command\":\"true\"}"),
                        finish(Message.FINISH_TOOL_CALLS, 60))
                .then(new LlmEvent.TextStart(), text("两个大参数调用都跑完了"),
                        new LlmEvent.TextEnd(), finish(Message.FINISH_STOP, 40));

        newEngine(mock, bus, store).run(Ctx.background(), "s-concl", "跑批");

        List<String> evts = events(store, "s-concl", "premature_stop_detected");
        assertEquals(1, evts.size(), "形状上仍会命中（长度判据的已知代价），但必须能被标注区分");
        assertTrue(evts.get(0).contains("\"concl\":true"), "应标为结论句，实际=" + evts.get(0));
        assertTrue(evts.get(0).contains("\"plan\":false"), "不得标为计划句，实际=" + evts.get(0));
    }

    /**
     * 性质 2：mock 脚本耗尽（output==0）必须跳过。
     *
     * <p>构造方式就是 mock 的真实耗尽路径：脚本给完一轮工具后不再给，
     * 后续每步都由 {@code MockLlmClient} 兜底成 14 字符 stop + Usage.ZERO。
     */
    @Test
    void mockScriptExhaustionIsNotCounted() {
        EventBus bus = new EventBus();
        SessionStore store = new InMemorySessionStore();
        store.create("s-mock", dir.toString(), "mock");

        // 只喂一步工具；第二轮起走脚本耗尽兜底（TextDelta + Finish(STOP, Usage.ZERO)）
        MockLlmClient mock = new MockLlmClient()
                .then(new LlmEvent.ToolCallReady("c1", "bash", "{\"command\":\"true\"}"),
                        finish(Message.FINISH_TOOL_CALLS, 60));

        AgentEngine.RunResult r = newEngine(mock, bus, store).run(Ctx.background(), "s-mock", "只要一步");

        List<String> evts = events(store, "s-mock", "premature_stop_detected");
        assertTrue(evts.isEmpty(),
                "脚本耗尽兜底文案（14 字符 / FINISH_STOP / 零工具）形状完全一致，"
                        + "必须靠 output==0 排除，否则全部 mock 测试都会留痕：" + evts);
        assertEquals("natural", r.stopReason());

        // 区分性断言（防空绿）：上一段之所以没留痕，可能不是 output==0 生效，
        // 而是压根没走到检测点。这里把同一条 14 字符收口改喂 output>0，
        // 若留痕出现，才证明「被排除」确实是 output 维度挡下的。
        EventBus bus2 = new EventBus();
        SessionStore store2 = new InMemorySessionStore();
        store2.create("s-mock2", dir.toString(), "mock");
        MockLlmClient mock2 = new MockLlmClient()
                .then(new LlmEvent.ToolCallReady("c1", "bash", "{\"command\":\"true\"}"),
                        finish(Message.FINISH_TOOL_CALLS, 60))
                .then(new LlmEvent.TextStart(), text("(mock 脚本耗尽，结束)"),
                        new LlmEvent.TextEnd(), finish(Message.FINISH_STOP, 14));
        newEngine(mock2, bus2, store2).run(Ctx.background(), "s-mock2", "只要一步");
        assertEquals(1, events(store2, "s-mock2", "premature_stop_detected").size(),
                "同文案仅 output 不同就必须留痕，否则上面那条空断言是假绿");
    }

    /** 没出过工具的纯文本首轮（正常回答）不算提前交卷 —— toolSteps>0 是硬前提。 */
    @Test
    void firstTurnPlainTextIsNotPremature() {
        EventBus bus = new EventBus();
        SessionStore store = new InMemorySessionStore();
        store.create("s-first", dir.toString(), "mock");

        MockLlmClient mock = new MockLlmClient()
                .then(new LlmEvent.TextStart(), text("好的，我先看看工作区。"),
                        new LlmEvent.TextEnd(), finish(Message.FINISH_STOP, 30));

        newEngine(mock, bus, store).run(Ctx.background(), "s-first", "打招呼");

        assertTrue(events(store, "s-first", "premature_stop_detected").isEmpty(),
                "零工具首轮属于正常应答，不是「做到一半交卷」");
    }

    /** 长正文收工不得留痕（阈值 200 之上）。 */
    @Test
    void longConclusionIsNotRecorded() {
        EventBus bus = new EventBus();
        SessionStore store = new InMemorySessionStore();
        store.create("s-long", dir.toString(), "mock");

        String longText = "结论如下。".repeat(60);   // 300 字符 > 200
        assertTrue(longText.length() > EngineDefaults.DEF_PREMATURE_STOP_MAX_CHARS);

        MockLlmClient mock = new MockLlmClient()
                .then(new LlmEvent.ToolCallReady("c1", "bash", "{\"command\":\"true\"}"),
                        finish(Message.FINISH_TOOL_CALLS, 60))
                .then(new LlmEvent.TextStart(), text(longText),
                        new LlmEvent.TextEnd(), finish(Message.FINISH_STOP, 500));

        newEngine(mock, bus, store).run(Ctx.background(), "s-long", "收尾");

        assertTrue(events(store, "s-long", "premature_stop_detected").isEmpty(),
                "长正文属于正常收工，不该进观测样本");
    }

    /**
     * 尾部标注只看句尾，不看句中 —— 防「问句在长文中段」被误判为征询。
     * 实测支撑：全库 23 条 stop+零工具样本里，征询句全部出现在 ≥2315 字符的长文
     * 末尾（「要我现在就改掉吗？」），而 len≤200 档的征询句为 0 条。
     */
    @Test
    void askingDetectionLooksAtTailOnly() {
        assertTrue(EngineSupport.isAsking("要我现在改吗？"));
        assertTrue(EngineSupport.isAsking("先进 P1 还是重启，你定？"));
        assertFalse(EngineSupport.isAsking("让我看一下预检的日志和痕迹。"));
        // 「现在」单独出现是陈述（真实样本：「工作区现在只剩 M .gitignore」）
        assertFalse(EngineSupport.isPlanTail("工作区现在只剩 M .gitignore。"));
        assertTrue(EngineSupport.isPlanTail("现在做第1条的到期开关反向验证。"));
        // 真实正样本（130 字符那条）必须被抓到，否则 plan 维度等于没有
        assertTrue(EngineSupport.isPlanTail("装配层的压缩模型也要看一眼，然后用 jar 做无侵入复现。"));
        assertTrue(EngineSupport.isConclusionTail("全部完成"));
        assertTrue(EngineSupport.isConclusionTail("父：已收到子报告"));
    }

    // ---------- 开关（第 3 步）：默认关，打开才补发，且只补一次 ----------

    private AgentEngine newEngine(MockLlmClient mock, EventBus bus, SessionStore store, boolean nudge) {
        ToolRegistry reg = new ToolRegistry(new Truncate(dir.resolve(".harness")));
        reg.register(new BashTool());
        EngineConfig cfg = new EngineConfig("mock", new ModelLimit(200_000, 0, 8_000), dir,
                false, false, 0, 5_000L, false, EngineConfig.Compaction.defaults(), nudge);
        return new AgentEngine(mock, reg, store, new DefaultPermissionEngine(RuleSet.yolo()),
                new ApprovalManager(bus), bus, cfg);
    }

    /**
     * 开关打开 → 真的补发一轮，且<b>封顶 1 次</b>。
     *
     * <p>脚本设计成「工具 → 计划句交卷 → 再交卷」，若无封顶，第二次交卷还会再顶一轮。
     * 用 requests() 数请求而不是只看 turns：turns 会被 steering 之类干扰，请求数才是真实代价。
     */
    @Test
    void nudgeWhenEnabledInjectsExactlyOnce() {
        EventBus bus = new EventBus();
        SessionStore store = new InMemorySessionStore();
        store.create("s-on", dir.toString(), "mock");

        MockLlmClient mock = new MockLlmClient()
                .then(new LlmEvent.ToolCallReady("c1", "bash", "{\"command\":\"true\"}"),
                        finish(Message.FINISH_TOOL_CALLS, 60))
                .then(new LlmEvent.TextStart(), text("让我看一下预检的日志和实际会话库里的痕迹。"),
                        new LlmEvent.TextEnd(), finish(Message.FINISH_STOP, 98))
                // 被 nudge 后再问一次，模型仍旧空手收口 → 不该再顶第三次
                .then(new LlmEvent.TextStart(), text("还是先这样吧。"),
                        new LlmEvent.TextEnd(), finish(Message.FINISH_STOP, 40));

        AgentEngine.RunResult r = newEngine(mock, bus, store, true).run(Ctx.background(), "s-on", "排查");

        // 1 次工具步 + 1 次交卷 + 1 次 nudge 补发 = 3 个请求；若封顶失效会是 4
        assertEquals(3, mock.requests().size(), "补发必须封顶 1 次，实际请求数=" + mock.requests().size());
        assertTrue(r.turns() <= 3, "轮数不应因补发失控，实际=" + r.turns());

        List<String> evts = events(store, "s-on", "premature_stop_detected");
        assertFalse(evts.isEmpty(), "开关打开仍应留痕");
        assertTrue(evts.get(0).contains("\"nudged\":true"), "应标已补发，实际=" + evts.get(0));

        // 注入的那条必须是引擎署名，否则前端会渲染成「你」说的话
        boolean injected = store.messages("s-on").stream()
                .anyMatch(m -> m.role() == Message.Role.USER && !m.isHumanTurn()
                        && m.text().contains("声明了接下来要做的事"));
        assertTrue(injected, "nudge 应以 origin=ENGINE 的 user 消息落库");
    }

    /** 开关打开但命中的是征询句 → 豁免，<b>不得</b>注入（否则等于授权越权写操作）。 */
    @Test
    void askingTailStaysExemptEvenWhenEnabled() {
        EventBus bus = new EventBus();
        SessionStore store = new InMemorySessionStore();
        store.create("s-ask", dir.toString(), "mock");

        MockLlmClient mock = new MockLlmClient()
                .then(new LlmEvent.ToolCallReady("c1", "bash", "{\"command\":\"true\"}"),
                        finish(Message.FINISH_TOOL_CALLS, 60))
                .then(new LlmEvent.TextStart(), text("改动都做完了，要我现在提交吗？"),
                        new LlmEvent.TextEnd(), finish(Message.FINISH_STOP, 30));

        newEngine(mock, bus, store, true).run(Ctx.background(), "s-ask", "提交前确认");

        assertEquals(2, mock.requests().size(), "征询句必须豁免，不能被顶着去执行写操作");
        List<String> evts = events(store, "s-ask", "premature_stop_detected");
        assertEquals(1, evts.size(), "仍要留痕，否则线上无从统计豁免占比");
        assertTrue(evts.get(0).contains("\"asking\":true"), "实际=" + evts.get(0));
        assertTrue(evts.get(0).contains("\"nudged\":false"), "实际=" + evts.get(0));
    }

    /** 开关关闭（默认）→ 只留痕不注入：这是 {@link #nudgeWhenEnabledInjectsExactlyOnce} 的对照组。 */
    @Test
    void disabledByDefaultInjectsNothing() {
        EventBus bus = new EventBus();
        SessionStore store = new InMemorySessionStore();
        store.create("s-off", dir.toString(), "mock");

        MockLlmClient mock = new MockLlmClient()
                .then(new LlmEvent.ToolCallReady("c1", "bash", "{\"command\":\"true\"}"),
                        finish(Message.FINISH_TOOL_CALLS, 60))
                .then(new LlmEvent.TextStart(), text("让我看一下预检的日志和实际会话库里的痕迹。"),
                        new LlmEvent.TextEnd(), finish(Message.FINISH_STOP, 98));

        newEngine(mock, bus, store, false).run(Ctx.background(), "s-off", "排查");

        assertEquals(2, mock.requests().size(), "默认关时不得多问一轮");
        List<String> evts = events(store, "s-off", "premature_stop_detected");
        assertEquals(1, evts.size(), "关着也要留痕，否则攒不到裁决数据");
        assertTrue(evts.get(0).contains("\"nudged\":false"), "实际=" + evts.get(0));
    }
}
