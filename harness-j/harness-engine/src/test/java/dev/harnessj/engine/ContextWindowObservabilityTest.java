package dev.harnessj.engine;

import dev.harnessj.ctx.Ctx;
import dev.harnessj.ctx.Span;
import dev.harnessj.event.EventBus;
import dev.harnessj.event.Events;
import dev.harnessj.llm.MockLlmClient;
import dev.harnessj.permission.ApprovalManager;
import dev.harnessj.permission.DefaultPermissionEngine;
import dev.harnessj.permission.RuleSet;
import dev.harnessj.schema.LlmEvent;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.ModelLimit;
import dev.harnessj.snapshot.SnapshotHook;
import dev.harnessj.store.InMemorySessionStore;
import dev.harnessj.store.SessionStore;
import dev.harnessj.tool.ToolRegistry;
import dev.harnessj.tool.Truncate;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 上下文窗口快照的三通道留痕（CR-1.7）：事件流（页面实时）、{@code event} 表（刷新后经 /api/stats 读回）、
 * Span 树（单次 run 里能定位当时窗口）。三处必须同值——回归最常见的正是"只补了一条"。
 */
class ContextWindowObservabilityTest {

    @TempDir
    Path dir;

    private AgentEngine engine(MockLlmClient llm, SessionStore store, ModelLimit limit, EventBus bus,
                               List<Events.ContextWindow> frames) {
        return engine(llm, store, limit, bus, frames, null);
    }

    private AgentEngine engine(MockLlmClient llm, SessionStore store, ModelLimit limit, EventBus bus,
                               List<Events.ContextWindow> frames,
                               dev.harnessj.context.SummaryCompactor.CompactionService svc) {
        store.create("s1", dir.toString(), "mock");
        bus.subscribe(Events.ContextWindow.class, frames::add);
        EngineConfig cfg = new EngineConfig("mock", limit, dir, false, false, 6, 1_000L, false,
                EngineConfig.Compaction.defaults());
        return new AgentEngine(llm, new ToolRegistry(new Truncate(dir.resolve(".harness"))), store,
                new DefaultPermissionEngine(RuleSet.yolo()), new ApprovalManager(bus), bus, cfg,
                SnapshotHook.noop(), svc);
    }

    @Test
    void 每步两帧_事件流event表span同值() {
        // context=200k，reserved=min(40000,8000)=8000 → usable=192000；threshold=0.6 → 水位 115200。
        ModelLimit limit = new ModelLimit(200_000, 0, 8_000);
        Message.Usage usage = new Message.Usage(9_000, 20, 0, 1_000, 500);   // prompt 三桶 = 10500
        MockLlmClient llm = new MockLlmClient()
                .then(new LlmEvent.TextDelta("答"), new LlmEvent.Finish(Message.FINISH_STOP, usage));
        SessionStore store = new InMemorySessionStore();
        EventBus bus = new EventBus();
        List<Events.ContextWindow> frames = new ArrayList<>();

        Span root = new Span("test-root");
        engine(llm, store, limit, bus, frames).run(Ctx.background().withAttribute(Ctx.SPAN_KEY, root), "s1", "打个招呼");

        assertEquals(2, frames.size(), "一轮一步应留 pre_request + measured 两帧，实际=" + frames.size());
        Events.ContextWindow pre = frames.get(0);
        assertEquals("pre_request", pre.phase());
        assertTrue(pre.estimated(), "还没有任何实测 usage 时整段靠密度估");
        assertTrue(pre.limit() > 0 && pre.known(), "窗口已声明");

        Events.ContextWindow m = frames.get(1);
        assertEquals("measured", m.phase());
        assertEquals(10_500, m.anchorTokens(), "锚点=本轮实测 prompt 三桶，实际=" + m.anchorTokens());
        assertEquals(115_200, m.watermark(), "水位线须与 Overflow.usableTokens 同值，实际=" + m.watermark());
        assertEquals(200_000, m.limit());
        assertFalse(m.estimated(), "有实测锚点后不再整段标估算");
        assertTrue(m.messages() > 0 && m.ratio() >= 0.2 && m.ratio() <= 1.2,
                "快照要带条数与密度：messages=" + m.messages() + " ratio=" + m.ratio());
        assertTrue(m.used() >= m.anchorTokens(), "used=" + m.used());
        assertTrue(m.guarded() >= m.used(), "判定值不小于显示值：guarded=" + m.guarded());

        // event 表（页面刷新后的读回源）：键名与事件字段严格一致，前端一套渲染吃两个来源
        String payload = store.latestEventPayload("s1", "context_window");
        assertNotNull(payload, "快照必须落 event 表");
        assertTrue(payload.startsWith("{") && payload.endsWith("}"), "payload 应是 JSON 对象：" + payload);
        assertTrue(payload.contains("\"phase\":\"measured\""), payload);
        assertTrue(payload.contains("\"anchorTokens\":" + m.anchorTokens()), "表里值要与事件同值：" + payload);
        assertTrue(payload.contains("\"watermark\":" + m.watermark()), payload);
        assertTrue(payload.contains("\"known\":true"), payload);

        // Span 树：run 树上看得到当时的窗口
        Span holder = null;
        for (Span s : flatten(root)) {
            if (s.attributes().containsKey("ctx_used")) holder = s;
        }
        assertNotNull(holder, "trace 树里应挂上 ctx_* 属性");
        assertEquals(m.used(), ((Number) holder.attributes().get("ctx_used")).longValue());
        assertEquals(m.limit(), ((Number) holder.attributes().get("ctx_limit")).longValue());
        assertEquals(false, holder.attributes().get("ctx_estimated"));
    }

    @Test
    void 未声明窗口时不报百分比也不外泄天文水位() {
        MockLlmClient llm = new MockLlmClient()
                .then(new LlmEvent.TextDelta("答"),
                        new LlmEvent.Finish(Message.FINISH_STOP, new Message.Usage(9_000, 20, 0, 0, 0)));
        SessionStore store = new InMemorySessionStore();
        EventBus bus = new EventBus();
        List<Events.ContextWindow> frames = new ArrayList<>();
        engine(llm, store, new ModelLimit(0, 0, 0), bus, frames)
                .run(Ctx.background(), "s1", "无窗口声明");

        Events.ContextWindow m = frames.get(frames.size() - 1);
        assertFalse(m.known(), "limit.context<=0 必须标为未知");
        assertEquals(0, m.watermark(), "绝不把 Long.MAX_VALUE 外发给页面");
        assertEquals(0, m.limit());
        assertEquals(9_000, m.anchorTokens(), "锚点仍是实测 prompt");
        assertTrue(m.used() >= m.anchorTokens(), "绝对占用照样要给（页面显示绝对值而不是 0%）：used=" + m.used());
        assertTrue(store.latestEventPayload("s1", "context_window").contains("\"known\":false"));
    }

    @Test
    void 手动压缩后补一帧让页面回落() {
        // /compact 没有 LLM step，是唯一"窗口骤降但不发请求"的状态变更——不补帧的话页面要等下次运行才回落。
        MockLlmClient llm = new MockLlmClient()
                .then(new LlmEvent.TextDelta("答"),
                        new LlmEvent.Finish(Message.FINISH_STOP, new Message.Usage(9_000, 20, 0, 0, 0)));
        SessionStore store = new InMemorySessionStore();
        EventBus bus = new EventBus();
        List<Events.ContextWindow> frames = new ArrayList<>();
        // 摘要轨替身：像真压缩那样把整段历史换成一条 summary（真实现走 SummaryCompactor，替身只造观测条件）
        List<dev.harnessj.store.Task.Compaction> calls = new ArrayList<>();
        dev.harnessj.context.SummaryCompactor.CompactionService svc = (c, sid, task) -> {
            calls.add(task);
            // 摘要轨的净效果=历史大幅变短（store 无按条删除接口，投影里保留但掐空）
            for (Message m : store.messages(sid)) {
                if (m.role() == Message.Role.SYSTEM) continue;
                store.replaceMessage(sid, m.withParts(List.of(
                        new dev.harnessj.schema.Part.Text("摘要", false))));
            }
            store.appendMessage(sid, new Message(dev.harnessj.schema.Ids.next(), Message.Role.ASSISTANT, null,
                    List.of(new dev.harnessj.schema.Part.Text("占位摘要", false)), null, Message.FINISH_STOP,
                    true, System.currentTimeMillis()));
        };
        AgentEngine engine = engine(llm, store, new ModelLimit(20_000, 0, 2_000), bus, frames, svc);
        engine.run(Ctx.background(), "s1", "先跑一轮");
        int before = frames.size();
        long beforeUsed = frames.get(before - 1).used();
        store.appendMessage("s1", Message.user(dev.harnessj.schema.Ids.next(), "再一句长一点的话".repeat(40)));

        try {
            engine.compactNow(Ctx.background(), "s1");
        } catch (Exception e) {
            throw new AssertionError("compactNow 不应抛", e);
        }

        assertEquals(1, calls.size(), "手动压缩应真正跑一次摘要轨");
        Events.ContextWindow last = frames.get(frames.size() - 1);
        assertTrue(frames.size() > before, "压缩后应再发一帧，实际帧数=" + frames.size());
        assertEquals("after_compact", last.phase(), "实际=" + last.phase());
        // 压缩重写了历史：上一次的实测 prompt 对应的是"已被摘要掉的旧内容"，必须整段按新视图重估
        assertTrue(last.estimated(), "压缩后无有效实测基线，页面据此打「~」");
        assertTrue(last.used() < beforeUsed, "占用应回落：before=" + beforeUsed + " after=" + last.used());
        assertTrue(store.latestEventPayload("s1", "context_window").contains("\"phase\":\"after_compact\""),
                "这一帧同样要能经 /api/stats 读回");
    }

    /** Span 树摊平（断言"任一节点带某属性"用，不假定挂在哪个节点上）。 */
    private static List<Span> flatten(Span s) {
        List<Span> out = new ArrayList<>();
        out.add(s);
        for (Span c : s.children()) out.addAll(flatten(c));
        return out;
    }
}
