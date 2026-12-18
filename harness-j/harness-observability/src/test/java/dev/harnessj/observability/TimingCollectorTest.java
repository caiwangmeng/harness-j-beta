package dev.harnessj.observability;

import dev.harnessj.ctx.Ctx;
import dev.harnessj.event.EventBus;
import dev.harnessj.event.Events;
import dev.harnessj.store.InMemorySessionStore;
import dev.harnessj.store.SessionStore;
import dev.harnessj.tool.ToolMiddleware;
import dev.harnessj.tool.ToolOutput;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 计时采集器的口径测试。锁的是<b>三个数相加不能超过总时长</b>这一条 —— 页面拿
 * 「模型 / 工具 / 等你」做终止决策，一旦互相重复计入（子智能体嵌套、execute 内部的审批、
 * 并发同名调用串数据），读数就会自相矛盾，比没数更坏。
 */
class TimingCollectorTest {

    private static final Path WD = Path.of("/tmp");

    private static ToolMiddleware.Call call(String sid, String callId, String name) {
        return new ToolMiddleware.Call(Ctx.background(), sid, callId, name);
    }

    /** 起一个已 attach 的采集器（tickAfter 设大，测试里不要真的每秒推事件）。 */
    private static TimingCollector collector(EventBus bus, SessionStore store) {
        return new TimingCollector(bus, store, 60_000L);
    }

    @Test
    void 工具耗时按callId配对且并发不串数据() throws Exception {
        EventBus bus = new EventBus();
        SessionStore store = new InMemorySessionStore();
        AtomicReference<Events.ToolTiming> a = new AtomicReference<>();
        AtomicReference<Events.ToolTiming> b = new AtomicReference<>();
        bus.subscribe(Events.ToolTiming.class, e -> {
            if ("c1".equals(e.callId())) a.set(e); else b.set(e);
        });
        TimingCollector tc = collector(bus, store);
        tc.attach();
        bus.publish(new Events.RunStarted("s1", WD.toString(), "做点事"));

        // 两个同名 bash 并发（引擎在全只读批次里就是这么跑的）：按工具名配对必然串
        tc.before(call("s1", "c1", "bash"), null, WD);
        tc.before(call("s1", "c2", "bash"), null, WD);
        Thread.sleep(30);
        tc.after(call("s1", "c2", "bash"), 120, null, WD, ToolOutput.ok("慢的那个"), null);
        Thread.sleep(20);
        tc.after(call("s1", "c1", "bash"), 10, null, WD, ToolOutput.ok("快的"), null);

        assertNotNull(a.get(), "c1 的计时事件必须到");
        assertNotNull(b.get(), "c2 的计时事件必须到");
        assertEquals(10, a.get().ms(), "c1 用的是 registry 给的 execMs，不能被 c2 的值污染");
        assertEquals(120, b.get().ms());
        assertEquals(2, store.recentEventPayloads("s1", TimingCollector.EV_TOOL, 10).size());
        tc.close();
    }

    @Test
    void 被拦截的调用不记耗时() {
        EventBus bus = new EventBus();
        SessionStore store = new InMemorySessionStore();
        TimingCollector tc = collector(bus, store);
        tc.attach();
        bus.publish(new Events.RunStarted("s1", WD.toString(), "x"));

        tc.before(call("s1", "c1", "bash"), null, WD);
        // execMs=-1 = before 拦截，压根没执行；记了就会把"等人审批"混进"命令跑了多久"
        tc.after(call("s1", "c1", "bash"), -1, null, WD, ToolOutput.error("权限拒绝"), null);

        assertTrue(store.recentEventPayloads("s1", TimingCollector.EV_TOOL, 10).isEmpty(),
                "未真实执行的调用不得落计时");
        tc.close();
    }

    @Test
    void 人工等待与工具区间重叠时不重复计入() throws Exception {
        EventBus bus = new EventBus();
        SessionStore store = new InMemorySessionStore();
        AtomicReference<Events.RunTiming> rt = new AtomicReference<>();
        bus.subscribe(Events.RunTiming.class, rt::set);
        TimingCollector tc = collector(bus, store);
        tc.attach();
        bus.publish(new Events.RunStarted("s1", WD.toString(), "x"));
        // web_fetch/task 的审批发生在 tool.execute 内部：整段 200ms 里有 100ms 是在等人点批准。
        // 数值必须来自真实睡眠 —— 伪造一个超过本轮总时长的 execMs 在现实里不可能出现，
        // 拿它断言只会得到"账目当然不平"的假失败。
        tc.before(call("s1", "c1", "web_fetch"), null, WD);
        long t0 = System.currentTimeMillis();
        Thread.sleep(60);
        long ask = System.currentTimeMillis();
        bus.publish(new Events.PermissionAsked("c1:web_fetch", "s1", "web_fetch", "http://x", "r", ask, ask + 10_000));
        Thread.sleep(60);
        bus.publish(new Events.PermissionResolved("c1:web_fetch", true, "once", "s1"));
        tc.after(call("s1", "c1", "web_fetch"), System.currentTimeMillis() - t0, null, WD,
                ToolOutput.ok("ok"), null);
        bus.publish(new Events.RunDone("s1", "natural", 1, 0d, 0L, 0L, null));

        Events.RunTiming e = rt.get();
        assertNotNull(e, "RunDone 必须给出分解");
        assertTrue(e.totalMs() >= 0);
        // 关键不变式：三项不得显著超过总时长（重复计入就会超）
        long sum = e.modelMs() + e.toolMs() + e.waitMs();
        assertTrue(sum <= e.totalMs() + 5,
                "三项相加(" + sum + ") 不得超过本轮总时长(" + e.totalMs() + ")，否则账目自相矛盾");
        assertTrue(e.waitMs() >= 55, "等人那段必须被记进 waitMs，实得=" + e.waitMs());
        assertEquals(1, e.tools());
        tc.close();
    }

    @Test
    void 子智能体耗时归并到父会话但不重复求和() {
        EventBus bus = new EventBus();
        SessionStore store = new InMemorySessionStore();
        AtomicReference<Events.RunTiming> rt = new AtomicReference<>();
        List<Events.ToolTiming> toolEvents = new java.util.concurrent.CopyOnWriteArrayList<>();
        bus.subscribe(Events.RunTiming.class, rt::set);
        bus.subscribe(Events.ToolTiming.class, toolEvents::add);
        TimingCollector tc = collector(bus, store);
        tc.attach();
        bus.publish(new Events.RunStarted("parent", WD.toString(), "x"));
        // 引擎在子会话开跑之前广播父子绑定
        bus.publish(new Events.SubagentStarted("parent", "sub-1", "探路"));

        // 父侧 task：execMs 覆盖子智能体全部墙钟
        tc.before(call("parent", "t1", "task"), null, WD);
        // 子智能体自己也会发 RunStarted/RunDone，父聚合不得被它开合或截断
        bus.publish(new Events.RunStarted("sub-1", WD.toString(), "子任务"));
        tc.before(call("sub-1", "c1", "bash"), null, WD);
        tc.after(call("sub-1", "c1", "bash"), 500, null, WD, ToolOutput.ok("find 结果"), null);
        bus.publish(new Events.RunDone("sub-1", "natural", 1, 0d, 0L, 0L, null));
        assertNull(rt.get(), "子会话的 RunDone 不得提前终结父 run");
        tc.after(call("parent", "t1", "task"), 1000, null, WD, ToolOutput.ok("报告"), null);
        bus.publish(new Events.RunDone("parent", "natural", 2, 0d, 0L, 0L, null));

        Events.RunTiming e = rt.get();
        assertNotNull(e, "父 run 收尾必须给出分解");
        // 子的 500ms 已含在父 task 的 1000ms 里，不能再加一次
        assertEquals(1000, e.toolMs(), "子智能体内部耗时不得重复计入 toolMs，实得=" + e.toolMs());
        // 但页面要能看见"子智能体里那条 bash 跑了 500ms"：事件归并到父会话 + 落在父会话库行
        assertEquals(2, toolEvents.size());
        Events.ToolTiming sub = toolEvents.stream().filter(x -> "c1".equals(x.callId())).findFirst().orElseThrow();
        assertEquals("parent", sub.sessionId(), "子智能体的计时要归并到父会话才看得见");
        assertEquals("sub-1", sub.subSession());
        assertEquals(500, sub.ms());
        // 父侧 task + 子侧 bash 都归并到父会话：父页面既能看到"task 总共 1s"，
        // 也能看到"其中那条 bash 500ms、且是子智能体里跑的"
        assertEquals(2, store.recentEventPayloads("parent", TimingCollector.EV_TOOL, 10).size(),
                "归并落库到父会话（否则父页面按会话回查不到）");
        assertEquals(0, store.recentEventPayloads("sub-1", TimingCollector.EV_TOOL, 10).size());
        // slowest 的口径 = 单次最长的工具调用（含 task 容器），故父侧 task 1000ms 胜出。
        // 子智能体里那条 bash 的 500ms 不靠这个字段透出，而是留在 toolDetail（带 sub 标记）
        // 供页面下钻 —— 两个字段各司其职，不为了"指到叶子"而把容器排掉（那样 bash 单独跑最慢时
        // 又要解释为何 task 不算，规则更绕）。
        assertEquals(1000, e.slowestMs(), "最慢单次调用应取真正最长的那次（task 容器）");
        assertEquals("task", e.slowestName());
        String detail = tc.summary("parent", 0);
        assertTrue(detail.contains("\"ms\":500"), "子智能体那条 bash 的耗时要能在明细里回查到：" + detail);
        assertTrue(detail.contains("\"sub\":\"sub-1\""), "明细必须标出来自子会话，页面才知是下钻项");
        tc.close();
    }

    @Test
    void 汇总给出逐轮与按callId回查明细() {
        EventBus bus = new EventBus();
        SessionStore store = new InMemorySessionStore();
        TimingCollector tc = collector(bus, store);
        tc.attach();
        bus.publish(new Events.RunStarted("s1", WD.toString(), "x"));
        tc.before(call("s1", "cA", "bash"), null, WD);
        tc.after(call("s1", "cA", "bash"), 321, null, WD, ToolOutput.ok("out"), null);
        bus.publish(new Events.RunDone("s1", "natural", 1, 0d, 0L, 0L, null));

        String json = tc.summary("s1", 0);
        // 历史工具卡的耗时只能靠 callId 回查（ToolState.Completed 把 startedAt 顶掉了）
        assertTrue(json.contains("\"toolDetail\""), "必须回传逐调用明细供历史贴读数：" + json);
        assertTrue(json.contains("\"callId\":\"cA\""), json);
        assertTrue(json.contains("\"ms\":321"), json);
        assertTrue(json.contains("\"runDetail\""), "必须回传逐轮耗时");
        assertTrue(json.contains("\"byTool\""));
        assertTrue(json.contains("\"totalMs\""));
        // 现场读数由 /api/timing 顶层给，summary 里不得重复塞一份
        assertFalse(json.contains("\"live\":"), "summary 只出历史聚合，现场由 currentRun 提供");

        // 没有进行中的 run 时，现场必须是 null 而不是报错或空对象
        assertEquals("null", tc.currentRunJson("s1"));
        assertEquals("[]", tc.inFlightJson("s1"));
        tc.close();
    }

    @Test
    void 未起run时的孤立调用不影响分解但事件仍发() {
        EventBus bus = new EventBus();
        SessionStore store = new InMemorySessionStore();
        AtomicReference<Events.ToolTiming> got = new AtomicReference<>();
        bus.subscribe(Events.ToolTiming.class, got::set);
        TimingCollector tc = collector(bus, store);
        tc.attach();
        tc.before(call("s9", "c1", "read_file"), null, WD);
        tc.after(call("s9", "c1", "read_file"), 5, null, WD, ToolOutput.ok("x"), null);
        assertNotNull(got.get(), "即便没有 run 现场（比如直接调 registry），耗时也要发出来");
        assertEquals("s9", got.get().sessionId());
        assertEquals(1, store.recentEventPayloads("s9", TimingCollector.EV_TOOL, 10).size());
        assertEquals("null", tc.currentRunJson("s9"), "没在跑的会话不得凭空造出现场读数");
        tc.close();
    }

    @Test
    void 中断标记识别bash被停止() {
        EventBus bus = new EventBus();
        SessionStore store = new InMemorySessionStore();
        AtomicReference<Events.ToolTiming> got = new AtomicReference<>();
        bus.subscribe(Events.ToolTiming.class, got::set);
        TimingCollector tc = collector(bus, store);
        tc.attach();
        bus.publish(new Events.RunStarted("s1", WD.toString(), "x"));
        tc.before(call("s1", "c1", "bash"), null, WD);
        // BashTool 取消路径的固定文案（ToolPrompts.BASH_ABORTED 带 ERR_ABORTED 标记）
        tc.after(call("s1", "c1", "bash"), 120, null, WD,
                ToolOutput.error("命令因任务取消被终止 (ERR_ABORTED)"), null);
        bus.publish(new Events.RunDone("s1", "cancelled:manual", 1, 0d, 0L, 0L, null));
        assertTrue(got.get().interrupted(), "用户主动停止要能被识别，否则会被当成卡死的命令");
        // 中断次数进汇总：页面据此说"其中 1 次是被你停掉的"，而不是"有 1 条命令跑了很久"
        assertTrue(tc.summary("s1", 0).contains("\"toolCalls\":1"), tc.summary("s1", 0));
        assertTrue(tc.summary("s1", 0).contains("\"runs\":1"), "RunDone 收尾必须落一条 run_timing");
        tc.close();
    }
}
