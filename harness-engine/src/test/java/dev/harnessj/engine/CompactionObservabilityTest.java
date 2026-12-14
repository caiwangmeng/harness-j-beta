package dev.harnessj.engine;

import dev.harnessj.common.ContextDefaults;
import dev.harnessj.ctx.Ctx;
import dev.harnessj.ctx.Span;
import dev.harnessj.event.EventBus;
import dev.harnessj.event.Events;
import dev.harnessj.llm.MockLlmClient;
import dev.harnessj.log.Level;
import dev.harnessj.log.Logs;
import dev.harnessj.permission.ApprovalManager;
import dev.harnessj.permission.DefaultPermissionEngine;
import dev.harnessj.permission.RuleSet;
import dev.harnessj.schema.Ids;
import dev.harnessj.schema.LlmEvent;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.ModelLimit;
import dev.harnessj.schema.Part;
import dev.harnessj.snapshot.SnapshotHook;
import dev.harnessj.store.InMemorySessionStore;
import dev.harnessj.store.SessionStore;
import dev.harnessj.store.Task;
import dev.harnessj.tool.ToolRegistry;
import dev.harnessj.tool.Truncate;
import dev.harnessj.tool.builtin.BashTool;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 压缩链路可观测性：三触发点归一后，事件流 / 日志专线 / Span 树三处都应留下同一件事的痕迹。
 *
 * <p>这三条通道受众不同（产品回放 / 运维排障 / 单次 run 性能树），回归时最容易出现的正是
 * 「只补了一条、另两条静默」——本测试把三条一起钉住。
 */
class CompactionObservabilityTest {

    @TempDir
    Path dir;

    /** 记录型日志实现：断言「打了什么、以什么级别、挂在哪条线上」。 */
    private static final class Recorder implements dev.harnessj.log.spi.LogProvider {
        final List<String> lines = new ArrayList<>();
        final Map<String, Object> lastTags = new java.util.concurrent.ConcurrentHashMap<>();

        @Override
        public String id() {
            return "recorder";
        }

        @Override
        public int priority() {
            return 10;
        }

        @Override
        public boolean enabled(String logger, Level level) {
            return true;
        }

        @Override
        public void write(String logger, Level level, Map<String, Object> tags, String message, Throwable error) {
            lines.add(level + " " + logger + " " + message + " " + tags);
        }
    }

    private final Recorder recorder = new Recorder();

    @AfterEach
    void tearDown() {
        Logs.use(null);
        Logs.setLevelSpec(null);
    }

    /** 摘要轨替身：像真摘要那样补一条 summary，把水位拉下来避免连触发。 */
    private static final class Spy implements dev.harnessj.context.SummaryCompactor.CompactionService {
        final List<Task.Compaction> calls = new ArrayList<>();
        SessionStore store;

        @Override
        public void compact(Ctx ctx, String sessionId, Task.Compaction task) {
            calls.add(task);
            if (store != null) {
                store.appendMessage(sessionId, new Message(Ids.next(), Message.Role.ASSISTANT, null,
                        List.of(new Part.Text("占位摘要", false)), null, Message.FINISH_STOP, true,
                        System.currentTimeMillis()));
            }
        }
    }

    @Test
    void 溢出触发压缩时事件日志与span三处留痕() {
        Logs.use(recorder);
        Logs.setLevelSpec("trace");

        Spy spy = new Spy();
        SessionStore store = new InMemorySessionStore();
        store.create("s1", dir.toString(), "mock");
        spy.store = store;

        // context=1000、预留 min(2000,2000)=1000? → 水位 = 1000-2000<0 兜底；usage 9000 必然触线（流内口径）。
        MockLlmClient llm = new MockLlmClient()
                .then(new LlmEvent.ToolCallReady("c1", "bash", "{\"command\":\"echo hi\"}"),
                        new LlmEvent.Finish(Message.FINISH_TOOL_CALLS, new Message.Usage(9_000, 10, 0, 0, 0)))
                .alwaysFn(req -> List.of(new LlmEvent.TextDelta("收尾"),
                        new LlmEvent.Finish(Message.FINISH_STOP, new Message.Usage(50, 5, 0, 0, 0))));

        ToolRegistry reg = new ToolRegistry(new Truncate(dir.resolve(".harness")));
        reg.register(new BashTool());
        EventBus bus = new EventBus();
        List<Events.CompactionStarted> started = new ArrayList<>();
        List<Events.CompactionFinished> finished = new ArrayList<>();
        bus.subscribe(Events.CompactionStarted.class, started::add);
        bus.subscribe(Events.CompactionFinished.class, finished::add);

        EngineConfig cfg = new EngineConfig("mock", new ModelLimit(10_000, 0, 2_000), dir,
                false, false, 3, 1_000L, false,
                new EngineConfig.Compaction(true, 0, ContextDefaults.DEF_PRUNE_PROTECT_TOKENS, false, 0.0, 0,
                        ContextDefaults.DEF_TAIL_BUDGET_RATIO, ContextDefaults.DEF_TAIL_CEILING_RATIO, 0, 0,
                        ContextDefaults.DEF_VIEW_WATERMARK_RATIO, ContextDefaults.DEF_VIEW_PROTECT_TURNS,
                        ContextDefaults.DEF_PRUNE_PROTECT_RATIO));
        AgentEngine engine = new AgentEngine(llm, reg, store, new DefaultPermissionEngine(RuleSet.yolo()),
                new ApprovalManager(bus), bus, cfg, SnapshotHook.noop(), spy);

        Span root = new Span("test-root");
        Ctx ctx = Ctx.background().withAttribute(Ctx.SPAN_KEY, root);
        engine.run(ctx, "s1", "跑个 echo");

        // 1) 事件流：至少一次成对的出现，且带触发来源与水位线
        assertFalse(started.isEmpty(), "应有 CompactionStarted 事件");
        assertFalse(finished.isEmpty(), "应有 CompactionFinished 事件");
        Events.CompactionStarted st = started.get(0);
        assertTrue(List.of("pre_check", "stream_finish", "manual").contains(st.reason()),
                "reason 应归一，实际=" + st.reason());
        assertTrue(st.watermark() > 0, "事件应带生效水位线");
        assertEquals(true, finished.get(0).ok());

        // 2) 任务本身也带来源（重启后队列里的任务同样能追溯）
        assertEquals(st.reason(), spy.calls.get(0).reason());

        // 3) 日志专线：触发与完成各一条，落在 dev.harnessj.compaction 上且带 session 维度
        String joined = String.join("\n", recorder.lines);
        assertTrue(joined.contains("dev.harnessj.compaction"), joined);
        assertTrue(joined.contains("trigger prompt="), "触发应打量化水位：" + joined);
        assertTrue(joined.contains("done ms="), "完成应打耗时与消息量：" + joined);
        assertTrue(joined.contains("session=s1"), "日志应带 session 维度：" + joined);

        // 4) Span 树：Tracer 零改动即可导出 Compaction 节点，且节点自身已闭合
        Span cs = findSpan(root, "Compaction");
        assertNotNull(cs, "trace 树里应挂上 Compaction span");
        assertTrue(cs.durationMillis() >= 0, "Compaction span 应已 end");
        assertTrue(cs.attributes().containsKey("reason"), "span 应带触发来源属性: " + cs.attributes());
        assertEquals(st.reason(), String.valueOf(cs.attributes().get("reason")));
    }

    private static Span findSpan(Span s, String name) {
        if (name.equals(s.name())) return s;
        for (Span c : s.children()) {
            Span f = findSpan(c, name);
            if (f != null) return f;
        }
        return null;
    }
}
