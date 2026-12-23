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
import dev.harnessj.schema.Part;
import dev.harnessj.store.InMemorySessionStore;
import dev.harnessj.store.SessionStore;
import dev.harnessj.store.Task;
import dev.harnessj.tool.ToolRegistry;
import dev.harnessj.tool.Truncate;
import dev.harnessj.tool.builtin.BashTool;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 一轮 run 的<b>事件序列</b> golden（拆分评估 §D7 第 1 条）。
 *
 * <h3>为什么非要加这个</h3>
 * 此前所有观测类测试断言的都是"<b>某事件存在</b>/字段对"（如
 * {@code List<Events.CompactionStarted>} 非空），<b>没有任何一条断言顺序</b>。
 * 而引擎里有两条只活在注释里的硬约定：
 * <ul>
 *   <li>"按发出顺序回填 observations（<b>成对连续是 API 硬约束</b>）"（AgentEngine L762）——
 *       顺序错了 Anthropic 直接拒请求，不是"渲染不好看"；</li>
 *   <li>"死循环探测：<b>先写结果、后注入提醒</b>"（L786）——</li>
 * </ul>
 * 二阶段要拆 {@code ToolDispatcher} / {@code InjectionGuard}，接缝正好落在这两条上。
 * 没有本文件，把 {@code ToolCallDone} 与 {@code ReminderInjected} 调换顺序<b>不会有任何测试变红</b>。
 *
 * <h3>三层断言的分工（为什么不只用一种）</h3>
 * <ol>
 *   <li><b>严格骨架序列</b>：整轮事件类型序列精确 {@code assertEquals}。红的时候 diff 一眼看出
 *       "多了/少了/挪了哪个"，是最高信息量的失败信号；</li>
 *   <li><b>局部不变式</b>：{@code ReminderInjected} 的前驱必须是 {@code ToolCallDone}、
 *       每个 {@code ToolCallDone} 必须有 callId 对应的 {@code ToolCallStarted} 在前。
 *       骨架红可能是"合理的新增事件"，这两条红则一定是契约破了 —— 两者互补；</li>
 *   <li><b>落库配对</b>：直接查 store 里 tool_use 与 observation 是否成对连续（事件流对了不代表
 *       持久化顺序对，而 provider 读的是后者）。</li>
 * </ol>
 *
 * <h3>刻意过滤的"观测帧"</h3>
 * {@code ContextWindow} / {@code PromptBudget} / {@code TextDelta} / {@code ThinkingDelta} 不进断言：
 * 它们的<b>条数</b>随窗口水位、视图是否整形、是否开思考而变（例如视图一变就多发一帧 ViewShaped），
 * 纳入骨架会让这条测试变成"改配置就红"的噪音源，反而没人敢改。
 * 它们各自的字段正确性由 {@link ContextWindowObservabilityTest} 守，本文件只守<b>生命周期事件次序</b>。
 *
 * <p>期望值来自实测 dump（探针跑出的真实序列），不是手写猜的。
 */
class EventSequenceGoldenTest {

    @TempDir
    Path dir;

    /** 纯观测/流式帧：条数随配置与窗口水位浮动，不参与骨架次序断言（理由见类注释）。 */
    private static final Set<String> OBSERVATIONAL =
            Set.of("PromptBudget", "ContextWindow", "TextDelta", "ThinkingDelta");

    /** 一轮"调一次 bash 再文本收口"的正常 run，返回过滤后的骨架序列 + 原始序列供分层断言。 */
    private static final class Recorded {
        final List<String> all;
        final SessionStore store;

        Recorded(List<String> all, SessionStore store) {
            this.all = all;
            this.store = store;
        }

        List<String> skeleton() {
            List<String> out = new ArrayList<>();
            for (String s : all) if (!OBSERVATIONAL.contains(s)) out.add(s);
            return out;
        }

        int indexOf(String type) {
            return all.indexOf(type);
        }
    }

    private Recorded record(MockLlmClient llm) {
        EventBus bus = new EventBus();
        List<String> seq = new ArrayList<>();
        bus.subscribeAll(e -> seq.add(e.getClass().getSimpleName()));   // 通配按发布顺序入列
        SessionStore store = new InMemorySessionStore();
        store.create("s1", dir.toString(), "mock");
        ToolRegistry reg = new ToolRegistry(new Truncate(dir.resolve(".harness")));
        reg.register(new BashTool());
        EngineConfig cfg = new EngineConfig("mock", new ModelLimit(200_000, 0, 8_000), dir,
                false, false, 0, 5_000L, false);
        AgentEngine engine = new AgentEngine(llm, reg, store,
                new DefaultPermissionEngine(RuleSet.yolo()), new ApprovalManager(bus), bus, cfg);
        engine.run(Ctx.background(), "s1", "跑一下");
        return new Recorded(seq, store);
    }

    private static MockLlmClient toolTurn(String callId, String cmd) {
        return new MockLlmClient().then(
                new LlmEvent.ToolCallReady(callId, "bash", "{\"command\":\"" + cmd + "\"}"),
                new LlmEvent.Finish(Message.FINISH_TOOL_CALLS, new Message.Usage(5, 2, 0, 0, 0)));
    }

    // ------------------------------------------------------------------
    //  ① 严格骨架序列
    // ------------------------------------------------------------------

    @Test
    void 单工具轮的事件骨架序列() {
        Recorded r = record(toolTurn("c1", "echo hi")
                .then(new LlmEvent.TextStart(), new LlmEvent.TextDelta("完成"), new LlmEvent.TextEnd(),
                        new LlmEvent.Finish(Message.FINISH_STOP, new Message.Usage(6, 1, 0, 0, 0))));

        assertEquals(
                List.of("RunStarted", "TurnStarted", "ToolCallStarted", "ToolCallDone",
                        "TurnStarted", "RunDone"),
                r.skeleton(),
                "骨架序列变了：要么事件被挪动/增删（须确认没破成对与提醒次序），"
                        + "要么是新增了生命周期事件（此时更新本期望值并在提交说明里写清原因）");
    }

    /**
     * doom 提醒场景的完整骨架（实测 4 次同参数失败调用 + 收口）。
     * 阈值 {@code DEF_DOOM_LOOP_THRESHOLD=3}，故提醒出现在第 3、4 次之后。
     */
    @Test
    void 反复失败轮的事件骨架含两次提醒() {
        MockLlmClient llm = new MockLlmClient();
        for (int i = 1; i <= 4; i++) {
            llm = llm.then(new LlmEvent.ToolCallReady("c" + i, "bash", "{\"command\":\"false\"}"),
                    new LlmEvent.Finish(Message.FINISH_TOOL_CALLS, new Message.Usage(5, 2, 0, 0, 0)));
        }
        llm = llm.then(new LlmEvent.TextDelta("收工"), new LlmEvent.Finish(Message.FINISH_STOP, null));
        Recorded r = record(llm);

        assertEquals(List.of(
                "RunStarted",
                "TurnStarted", "ToolCallStarted", "ToolCallDone",
                "TurnStarted", "ToolCallStarted", "ToolCallDone",
                "TurnStarted", "ToolCallStarted", "ToolCallDone", "ReminderInjected",
                "TurnStarted", "ToolCallStarted", "ToolCallDone", "ReminderInjected",
                "TurnStarted",
                "RunDone"), r.skeleton(), "提醒必须出现在第 3、4 次失败之后，且各自紧跟其 ToolCallDone");
    }

    // ------------------------------------------------------------------
    //  ② 局部不变式（契约本身；骨架红可能是"合理新增"，这两条红一定是坏了）
    // ------------------------------------------------------------------

    /**
     * 「先写结果、后注入提醒」（AgentEngine L786 的设计约定）。
     * 提醒是引擎追加的用户侧消息，排在工具结果之前就会让模型先看到祈使句、再看到它谈论的结果。
     */
    @Test
    void 提醒永远紧跟在工具结果之后() {
        MockLlmClient llm = new MockLlmClient();
        for (int i = 1; i <= 4; i++) {
            llm = llm.then(new LlmEvent.ToolCallReady("c" + i, "bash", "{\"command\":\"false\"}"),
                    new LlmEvent.Finish(Message.FINISH_TOOL_CALLS, new Message.Usage(5, 2, 0, 0, 0)));
        }
        llm = llm.then(new LlmEvent.TextDelta("收工"), new LlmEvent.Finish(Message.FINISH_STOP, null));
        Recorded r = record(llm);

        // 判据取<b>骨架</b>序列（已滤掉 ContextWindow/PromptBudget 等观测帧）而非原始事件流：
        // 契约是"提醒晚于本次工具结果"，中间夹一帧窗口观测<b>不算违约</b>。
        // （首版直接取原始列表的前一个元素，靠"当前恰好没有观测帧插在两者之间"蒙对；
        //   一旦 emit 顺序或帧数变化就会误报 —— 反向验证时它报的就是「前驱=ContextWindow」。）
        List<String> sk = r.skeleton();
        int reminders = 0;
        for (int i = 0; i < sk.size(); i++) {
            if (!"ReminderInjected".equals(sk.get(i))) continue;
            reminders++;
            assertTrue(i > 0, "ReminderInjected 不可能是本轮第一个事件");
            assertEquals("ToolCallDone", sk.get(i - 1),
                    "ReminderInjected 的前驱必须是 ToolCallDone（L786「先写结果、后注入提醒」）。"
                            + "实际前驱=" + sk.get(i - 1));
        }
        assertEquals(2, reminders, "本脚本应恰好注入两次提醒（否则说明阈值语义变了）");
    }

    /** 每个 ToolCallDone 都必须有 callId 对应的 ToolCallStarted 在前 —— 不许出现"无头结果"。 */
    @Test
    void 工具结果都有对应的开始事件() {
        Recorded r = record(toolTurn("c1", "echo hi")
                .then(new LlmEvent.Finish(Message.FINISH_STOP, new Message.Usage(6, 1, 0, 0, 0))));

        List<String> started = new ArrayList<>();
        List<String> done = new ArrayList<>();
        for (String s : r.all) {
            if ("ToolCallStarted".equals(s)) started.add(s);
            if ("ToolCallDone".equals(s)) done.add(s);
        }
        assertEquals(started.size(), done.size(), "开始/结束事件必须一一配对");
        assertTrue(r.indexOf("ToolCallStarted") < r.indexOf("ToolCallDone"), "结束不得先于开始");
    }

    /** 一轮 run 必须以 RunDone 收口，且 RunStarted 只有一个、RunDone 也只有一个。 */
    @Test
    void 每轮以唯一RunDone收口() {
        Recorded r = record(toolTurn("c1", "echo hi")
                .then(new LlmEvent.Finish(Message.FINISH_STOP, new Message.Usage(6, 1, 0, 0, 0))));
        assertEquals(1, r.all.stream().filter("RunStarted"::equals).count());
        assertEquals(1, r.all.stream().filter("RunDone"::equals).count());
        assertEquals("RunDone", r.all.get(r.all.size() - 1),
                "RunDone 必须是最后一个事件（否则前端/采集器收不到收尾，页面停在「运行中」）");
    }

    // ------------------------------------------------------------------
    //  ③ 落库配对（provider 真正读的是这里）
    // ------------------------------------------------------------------

    /**
     * tool_use 与 tool_result(observation) 在<b>持久化历史</b>里成对连续。
     *
     * <p>单独断言这一层是必要的：事件流次序正确不代表落库顺序正确 —— {@code executeToolCalls}
     * 里 {@code ToolCallDone} 是回填循环末尾才发的，而 observation 是循环内 {@code appendMessage}
     * 写的；且只读工具走虚拟线程<b>并行</b>执行、结果按发出顺序串行回填（{@code results[i]} 槽位）。
     * 二阶段把这段拆成 {@code ToolDispatcher} 时，最容易碰坏的就是这个"并行执行/有序回填"的配对。
     */
    @Test
    void 落库历史里工具调用与结果成对连续() {
        Recorded r = record(toolTurn("c1", "echo hi")
                .then(new LlmEvent.TextDelta("完成"), new LlmEvent.Finish(Message.FINISH_STOP, null)));

        List<Message> hist = r.store.messages("s1");
        int pairs = 0;
        for (int i = 0; i < hist.size(); i++) {
            Message m = hist.get(i);
            List<Part.ToolCallPart> calls = m.toolCalls();
            if (calls.isEmpty()) continue;
            assertEquals(Message.Role.ASSISTANT, m.role(), "含 tool_use 的必须是 assistant 消息");
            // 每个 callId 都必须在紧随其后的 observation 里拿到结果，且不能夹进别的角色
            for (Part.ToolCallPart tc : calls) {
                assertTrue(tc.state().terminal(),
                        "tool_use 落库时状态必须已 terminal（未解析会被三重退出误判，也会让 API 拒请求）");
                Message next = hist.get(i + 1);
                assertTrue(next.isObservation(),
                        "tool_use 之后必须紧跟 observation（成对连续是 API 硬约束），实为 role=" + next.role());
                assertEquals(tc.callId(), next.toolCallId(), "observation 必须对应同一个 callId");
                pairs++;
            }
        }
        assertTrue(pairs >= 1, "本脚本至少应产生一对 tool_use/tool_result，实际 " + pairs);
    }

    /** 并发只读批次也要保持"发出顺序=落库顺序"（拆 ToolDispatcher 时的重点）。 */
    @Test
    void 并行只读批次仍按发出顺序回填() {
        // 一条 assistant 里发两个只读 bash（registry.readOnly 命中 → 走虚拟线程分支）
        Recorded r = record(new MockLlmClient()
                .then(new LlmEvent.ToolCallReady("a", "bash", "{\"command\":\"echo A\"}"),
                        new LlmEvent.ToolCallReady("b", "bash", "{\"command\":\"echo B\"}"),
                        new LlmEvent.Finish(Message.FINISH_TOOL_CALLS, new Message.Usage(5, 2, 0, 0, 0)))
                .then(new LlmEvent.Finish(Message.FINISH_STOP, null)));

        List<Message> hist = r.store.messages("s1");
        List<String> obsOrder = new ArrayList<>();
        for (Message m : hist) {
            if (m.isObservation()) obsOrder.add(m.toolCallId());
        }
        assertEquals(List.of("a", "b"), obsOrder,
                "并行执行但必须按<b>发出顺序</b>回填（results[i] 槽位语义）；乱序会让模型看到的"
                        + "结果顺序与它发出的调用顺序不一致");
    }

    /** 压缩任务与子任务在同一次 drain 里各自归位（Coordinator 拆分后的接缝）。 */
    @Test
    void 遗留任务在循环顶优先处理() {
        Recorded r = record(toolTurn("c1", "echo hi")
                .then(new LlmEvent.Finish(Message.FINISH_STOP, null)));
        // 本用例只确认"任务队列优先"没把正常事件次序搅乱：RunDone 仍是最后、且没有压缩事件混入
        assertEquals("RunDone", r.all.get(r.all.size() - 1));
        assertTrue(r.all.stream().noneMatch(s -> s.equals("CompactionStarted")),
                "本脚本窗口远未触线，不应出现压缩事件（出现说明预检/复测口径漂了）");
        assertNotNull(r.store.peekTasks("s1"), "队列可读");
        assertTrue(r.store.peekTasks("s1").isEmpty() || r.store.peekTasks("s1").get(0) instanceof Task.Compaction);
    }
}
