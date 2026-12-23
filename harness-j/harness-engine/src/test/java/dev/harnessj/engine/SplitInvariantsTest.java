package dev.harnessj.engine;

import dev.harnessj.ctx.Ctx;
import dev.harnessj.event.EventBus;
import dev.harnessj.event.Events;
import dev.harnessj.llm.MockLlmClient;
import dev.harnessj.permission.ApprovalManager;
import dev.harnessj.permission.DefaultPermissionEngine;
import dev.harnessj.permission.Rule;
import dev.harnessj.permission.RuleSet;
import dev.harnessj.schema.LlmEvent;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.ModelLimit;
import dev.harnessj.snapshot.SnapshotHook;
import dev.harnessj.store.InMemorySessionStore;
import dev.harnessj.store.SessionStore;
import dev.harnessj.tool.ToolRegistry;
import dev.harnessj.tool.Truncate;
import dev.harnessj.tool.builtin.BashTool;
import dev.harnessj.tool.builtin.TaskTool;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 拆分后必须锁死的两条不变式（拆分评估 §D7）。
 *
 * <p>这两条都不是"新增功能"的测试，而是<b>把既有设计约定变成可执行断言</b>：
 * <ol>
 *   <li>{@code RunState} 必须 per-run —— 类注释里记着实测事故（blocked 跨 run 残留会让之后
 *       每个会话的每轮都在第一次工具调用后立刻 break），但此前<b>没有</b>自动化用例锁死它；</li>
 *   <li>子引擎必须复用父的 {@link WindowGauge}，且子会话的计量缓存必须在子 run 结束时回收
 *       （{@code sub-*} 会话全工程没有删除路径，不回收就是每次 task 调用永久泄漏一条）。</li>
 * </ol>
 * 前者防"拆分时把状态挂成引擎字段"，后者防"共享实例被换成各自 new"与"finally 被顺手删掉"。
 *
 * <p><b>刻意不覆盖</b>「子会话用量回计父会话」：父会话 {@code inputTokens} 的唯一写入路径是
 * observability 层的 {@code CostTracker}（engine 模块不依赖 observability），在 engine 的单测里
 * 父子两边的 token 都是 0，造不出有意义的非零断言。该逻辑归 {@code tools-verify/IntegrationCheck}
 * 与 observability 的测试，不在本文件职责内 —— 写一个"两边都是 0 也算过"的断言是自欺。
 */
class SplitInvariantsTest {

    @TempDir
    Path dir;

    private AgentEngine engine(MockLlmClient llm, SessionStore store, EventBus bus, EngineConfig cfg) {
        return new AgentEngine(llm, registry(), store, new DefaultPermissionEngine(RuleSet.yolo()),
                new ApprovalManager(bus), bus, cfg, SnapshotHook.noop(), null);
    }

    private ToolRegistry registry() {
        ToolRegistry r = new ToolRegistry(new Truncate(dir.resolve(".harness")));
        r.register(new BashTool());
        return r;
    }

    private EngineConfig cfg(boolean continueOnDeny) {
        return new EngineConfig("mock", new ModelLimit(200_000, 0, 8_000), dir,
                false, false, 6, 1_000L, continueOnDeny, EngineConfig.Compaction.defaults());
    }

    /**
     * 同一引擎实例上连跑两个 run：第一个 run 因权限拒绝被 blocked，第二个 run 必须照常跑完。
     *
     * <p>断言的是 {@code RunState} 的 per-run 隔离：若有人把它改成引擎字段（或塞进某个跨 run 的
     * 上下文对象并缓存），{@code blocked=true} 就会残留，第二个 run 在第一次工具调用后立刻 break，
     * 表现为「模型说要核查，然后没下文」—— 即类注释里记录过的那次线上事故。
     */
    @Test
    void 一次run被拒绝_下一次run不受影响() {
        MockLlmClient llm = new MockLlmClient()
                // run1：模型要跑 bash，但规则集把 bash 判成 DENY → rs.blocked = true → stop=blocked
                .then(new LlmEvent.ToolCallReady("c1", "bash", "{\"command\":\"rm -rf /\"}"),
                        new LlmEvent.Finish(Message.FINISH_TOOL_CALLS, null))
                // run2：同一个会话、同一个引擎实例，纯文本收口
                .then(new LlmEvent.TextDelta("第二轮正常作答"),
                        new LlmEvent.Finish(Message.FINISH_STOP, null));
        SessionStore store = new InMemorySessionStore();
        EventBus bus = new EventBus();
        store.create("s1", dir.toString(), "mock");

        RuleSet denyBash = new RuleSet();
        denyBash.add(new Rule("bash", "*", Rule.Action.DENY));
        // continueLoopOnDeny=false：拒绝即终止本轮 —— 这样 blocked 才会被置起来，才有东西可残留
        AgentEngine engine = new AgentEngine(llm, registry(), store,
                new DefaultPermissionEngine(denyBash), new ApprovalManager(bus), bus, cfg(false),
                SnapshotHook.noop(), null);

        AgentEngine.RunResult r1 = engine.run(Ctx.background(), "s1", "删掉整个盘");
        assertTrue(r1.stopReason().startsWith("blocked"), "第一轮应因权限拒绝而 blocked，实为 " + r1.stopReason());

        AgentEngine.RunResult r2 = engine.run(Ctx.background(), "s1", "说句话");
        assertEquals("natural", r2.stopReason(),
                "第二轮必须自然收口：若 RunState 跨 run 残留，这里会变成 blocked（类注释记录过的事故）");
        assertTrue(llm.turnCount() >= 2, "第二轮应真的发出请求，而不是被残留状态短路");
        List<Message> msgs = store.messages("s1");
        boolean answered = msgs.stream().anyMatch(m -> m.text() != null && m.text().contains("第二轮正常作答"));
        assertTrue(answered, "第二轮的回答必须落库");
    }

    /**
     * 子智能体必须复用父的 {@link WindowGauge}，且子会话的计量缓存在子 run 结束后被回收。
     *
     * <p>两段断言各有针对：
     * <ul>
     *   <li>{@code loadRatioState(subSid) != null} —— 证明子 run 确实<b>经过 Gauge 采样</b>
     *       （子引擎拿到的是共享实例而非各造一份；采样会写 store，所以有真源可查）；</li>
     *   <li>Gauge 内存里<b>不再</b>留有子 sid —— 证明 {@code runSubagent} 的 finally 回收在位
     *       （子会话无删除路径，不回收即永久泄漏）。</li>
     * </ul>
     * 用反射读 Gauge 的缓存 map 是刻意的：这条不变式是"内部资源不泄漏"，
     * 没有任何对外 API 能观测到它，不反射就断言不了。
     */
    @Test
    void 子智能体复用父Gauge_且子会话缓存被回收() throws Exception {
        Message.Usage usage = new Message.Usage(9_000, 20, 0, 1_000, 500);
        MockLlmClient llm = new MockLlmClient()
                // 父 run 第一步：派一个子智能体
                .then(new LlmEvent.ToolCallReady("t1", "task",
                                "{\"prompt\":\"探查一下\",\"subagent_type\":\"explore\"}"),
                        new LlmEvent.Finish(Message.FINISH_TOOL_CALLS, usage))
                // 子 run：一句话报告就收口（usage 非空 → 会触发密度采样落库）
                .then(new LlmEvent.TextDelta("子报告：没找到"),
                        new LlmEvent.Finish(Message.FINISH_STOP, usage))
                // 父 run 第二步：收口
                .then(new LlmEvent.TextDelta("父：已收到子报告"),
                        new LlmEvent.Finish(Message.FINISH_STOP, usage));
        SessionStore store = new InMemorySessionStore();
        EventBus bus = new EventBus();
        List<Events.SubagentStarted> starts = new ArrayList<>();
        bus.subscribe(Events.SubagentStarted.class, starts::add);

        store.create("s-parent", dir.toString(), "mock");
        ToolRegistry reg = registry();
        TaskTool taskTool = new TaskTool();
        reg.register(taskTool);
        AgentEngine engine = new AgentEngine(llm, reg, store, new DefaultPermissionEngine(RuleSet.yolo()),
                new ApprovalManager(bus), bus, cfg(true), SnapshotHook.noop(), null);
        taskTool.bindRunner(engine);

        engine.run(Ctx.background(), "s-parent", "去查一下");

        assertEquals(1, starts.size(), "应派生一个子会话");
        String subSid = starts.get(0).subSessionId();
        assertTrue(subSid.startsWith("sub-"), "子会话 id 约定为 sub- 前缀，实为 " + subSid);
        assertEquals("s-parent", starts.get(0).parentSessionId(), "父子绑定应指向发起方会话");

        // ① 子 run 确实经过 Gauge 采样：ratio 真源在 store，故可据此判定共享实例生效
        double[] subRatio = store.loadRatioState(subSid);
        assertNotNull(subRatio, "子会话应完成动态密度采样（证明子引擎复用了父的 WindowGauge）");

        // ② 子会话的内存缓存已被 finally 回收（无删除路径 → 不回收即永久泄漏）
        WindowGauge gauge = (WindowGauge) field(engine, "gauge");
        Map<String, ?> ratios = (Map<String, ?>) field(gauge, "tokenRatios");
        assertFalse(ratios.containsKey(subSid),
                "子 run 结束后必须 evict 子会话缓存（拆分评估 §D1③：sub-* 会话没有删除路径）");
        // 父会话的缓存不该被子 run 顺手带走：清理只针对"会话 == 本次 run"的那一个
        assertTrue(ratios.containsKey("s-parent"), "父会话缓存不应被子 run 的 evict 误清");
    }

    private static Object field(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }
}
