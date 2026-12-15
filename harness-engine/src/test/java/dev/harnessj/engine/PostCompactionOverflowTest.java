package dev.harnessj.engine;

import dev.harnessj.common.ContextDefaults;
import dev.harnessj.common.EngineDefaults;
import dev.harnessj.ctx.Ctx;
import dev.harnessj.event.EventBus;
import dev.harnessj.event.Events;
import dev.harnessj.llm.LlmException;
import dev.harnessj.llm.MockLlmClient;
import dev.harnessj.permission.ApprovalManager;
import dev.harnessj.permission.DefaultPermissionEngine;
import dev.harnessj.permission.RuleSet;
import dev.harnessj.schema.Ids;
import dev.harnessj.schema.LlmEvent;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.ModelLimit;
import dev.harnessj.schema.Part;
import dev.harnessj.schema.ToolDefinition;
import dev.harnessj.snapshot.SnapshotHook;
import dev.harnessj.store.InMemorySessionStore;
import dev.harnessj.store.SessionStore;
import dev.harnessj.store.Task;
import dev.harnessj.tool.BaseTool;
import dev.harnessj.tool.ToolOutput;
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
 * 溢出恢复链路（CTX-01/02/03/04）：provider 报的 ContextOverflow 必须接回压缩路径而非直接停机；
 * 无 usage 时预检估算兜底；thinking Phase1 的触线不被丢弃；声明窗口失真时实测回落。
 */
class PostCompactionOverflowTest {

    @TempDir
    Path dir;

    /** 只读小输出工具，制造工具轮而不依赖 bash 副作用。 */
    private static final class BlobTool implements BaseTool {
        public String name() {
            return "blob";
        }

        public boolean readOnly() {
            return true;
        }

        public ToolDefinition definition() {
            return new ToolDefinition(name(), "big", "{\"type\":\"object\"}");
        }

        public ToolOutput execute(Context ctx) {
            return ToolOutput.ok("ok");
        }
    }

    /**
     * 仿真摘要轨：把非 system 历史掐短（真实压缩的净效果），落 summary，auto 时补 continue 真人消息。
     * 记录每次压缩发生时的 LLM 请求数，用于断言"压缩先于 Phase2"。
     */
    private static final class ReducingSpy implements dev.harnessj.context.SummaryCompactor.CompactionService {
        final List<Task.Compaction> calls = new ArrayList<>();
        final List<Integer> llmCallsAtCompact = new ArrayList<>();
        SessionStore store;
        MockLlmClient llm;

        @Override
        public void compact(Ctx ctx, String sessionId, Task.Compaction task) {
            calls.add(task);
            if (llm != null) llmCallsAtCompact.add(llm.turnCount());
            for (Message m : store.messages(sessionId)) {
                if (m.role() == Message.Role.SYSTEM) continue;
                store.replaceMessage(sessionId, m.withParts(List.of(new Part.Text("摘要", false))));
            }
            store.appendMessage(sessionId, new Message(Ids.next(), Message.Role.ASSISTANT, null,
                    List.of(new Part.Text("占位摘要", false)), null, Message.FINISH_STOP, true,
                    System.currentTimeMillis()));
            if (task.auto()) {
                store.appendMessage(sessionId, Message.user(Ids.next(),
                        dev.harnessj.common.prompts.SummaryPrompts.COMPACT_CONTINUE));
            }
        }
    }

    private AgentEngine engine(MockLlmClient llm, SessionStore store, ModelLimit limit,
                               EngineConfig.Compaction cmp, ReducingSpy spy, boolean thinking, EventBus bus) {
        store.create("s1", dir.toString(), "mock");
        spy.store = store;
        spy.llm = llm;
        ToolRegistry reg = new ToolRegistry(new Truncate(dir.resolve(".harness")));
        reg.register(new BlobTool());
        EngineConfig cfg = new EngineConfig("mock", limit, dir, thinking, false, 6, 1_000L, false, cmp);
        return new AgentEngine(llm, reg, store, new DefaultPermissionEngine(RuleSet.yolo()),
                new ApprovalManager(bus), bus, cfg, SnapshotHook.noop(), spy);
    }

    private static EngineConfig.Compaction cmp(boolean auto) {
        return new EngineConfig.Compaction(auto, 0, ContextDefaults.DEF_PRUNE_PROTECT_TOKENS, false, 0.0, 0,
                ContextDefaults.DEF_TAIL_BUDGET_RATIO, ContextDefaults.DEF_TAIL_CEILING_RATIO, 0, 0,
                ContextDefaults.DEF_VIEW_WATERMARK_RATIO, ContextDefaults.DEF_VIEW_PROTECT_TURNS,
                ContextDefaults.DEF_PRUNE_PROTECT_RATIO);
    }

    /** CTX-02：provider 首次报 413 → 压缩 → 重试一次成功，自然收尾（不再直接停机）。 */
    @Test
    void provider报溢出_转压缩并重试一次成功() {
        MockLlmClient llm = new MockLlmClient()
                .thenFn(req -> {
                    throw new LlmException.ContextOverflowError("prompt too large");
                })
                .alwaysFn(req -> List.of(new LlmEvent.TextDelta("收尾"),
                        new LlmEvent.Finish(Message.FINISH_STOP, new Message.Usage(50, 5, 0, 0, 0))));
        ReducingSpy spy = new ReducingSpy();
        EventBus bus = new EventBus();
        List<Events.CompactionStarted> started = new ArrayList<>();
        bus.subscribe(Events.CompactionStarted.class, started::add);

        AgentEngine.RunResult r = engine(llm, new InMemorySessionStore(), new ModelLimit(200_000, 0, 8_000),
                cmp(true), spy, false, bus).run(Ctx.background(), "s1", "来个大输出");

        assertEquals("natural", r.stopReason(), "压缩后重试成功应自然收尾，实际=" + r.stopReason());
        assertEquals(2, llm.turnCount(), "413 那次 + 压缩后重试一次");
        assertEquals(1, spy.calls.size(), "应触发一次压缩");
        assertTrue(started.stream().anyMatch(s -> s.reason().equals("provider_413")),
                "压缩来源应归一为 provider_413");
    }

    /** CTX-02：provider 持续报 413 → 恢复一次后仍失败 → 显式 llm_error（不静默、不无限压缩）。 */
    @Test
    void provider持续溢出_恢复超限显式失败() {
        MockLlmClient llm = new MockLlmClient().alwaysFn(req -> {
            throw new LlmException.ContextOverflowError("still too large");
        });
        ReducingSpy spy = new ReducingSpy();
        AgentEngine.RunResult r = engine(llm, new InMemorySessionStore(), new ModelLimit(12_000, 0, 2_000),
                cmp(true), spy, false, new EventBus()).run(Ctx.background(), "s1", "来个大输出");

        assertTrue(r.stopReason().startsWith(EngineDefaults.DEF_STOP_LLM_ERROR_PREFIX),
                "恢复超限应显式 llm_error，实际=" + r.stopReason());
        assertEquals(EngineDefaults.DEF_OVERFLOW_RECOVERY_LIMIT + 1, llm.turnCount(), "恢复一次后第二次仍失败即停");
        assertEquals(EngineDefaults.DEF_OVERFLOW_RECOVERY_LIMIT, spy.calls.size(), "压缩只触发恢复上限次数");
    }

    /** CTX-02：auto=false 时 provider 413 不走自动压缩，显式失败（手动 /compact 仍可用）。 */
    @Test
    void auto关闭时provider溢出不自动压缩() {
        MockLlmClient llm = new MockLlmClient().alwaysFn(req -> {
            throw new LlmException.ContextOverflowError("too large");
        });
        ReducingSpy spy = new ReducingSpy();
        AgentEngine.RunResult r = engine(llm, new InMemorySessionStore(), new ModelLimit(12_000, 0, 2_000),
                cmp(false), spy, false, new EventBus()).run(Ctx.background(), "s1", "来个大输出");

        assertTrue(r.stopReason().startsWith(EngineDefaults.DEF_STOP_LLM_ERROR_PREFIX));
        assertEquals(0, spy.calls.size(), "auto=false 不应自动压缩");
        assertEquals(1, llm.turnCount(), "不重试");
    }

    /** CTX-04：声明 1M 但 provider 报 413 → 本会话窗口按最近实测 prompt×1.1 回落并落事件。 */
    @Test
    void 声明窗口失真_provider报溢出后实测回落() {
        MockLlmClient llm = new MockLlmClient()
                .then(new LlmEvent.ToolCallReady("c1", "blob", "{}"),
                        new LlmEvent.Finish(Message.FINISH_TOOL_CALLS, new Message.Usage(50_000, 10, 0, 0, 0)))
                .thenFn(req -> {
                    throw new LlmException.ContextOverflowError("real window smaller than declared");
                })
                .alwaysFn(req -> List.of(new LlmEvent.TextDelta("收尾"),
                        new LlmEvent.Finish(Message.FINISH_STOP, new Message.Usage(50, 5, 0, 0, 0))));
        ReducingSpy spy = new ReducingSpy();
        SessionStore store = new InMemorySessionStore();
        engine(llm, store, new ModelLimit(1_000_000, 0, 393_216), cmp(true), spy, false, new EventBus())
                .run(Ctx.background(), "s1", "跑一轮");

        String payload = store.latestEventPayload("s1", "context_limit_adjusted");
        assertNotNull(payload, "应落 context_limit_adjusted 事件");
        assertTrue(payload.contains("\"to\":55000"), "窗口应回落到 50000×1.1=55000：" + payload);
        assertTrue(spy.calls.stream().anyMatch(c -> c.reason().equals("provider_413")));
    }

    /** CTX-01：provider 全程不回 usage，预检整段估算仍触发压缩，且留 overflow_check 痕迹。 */
    @Test
    void 全程无usage_预检估算仍触发压缩() {
        MockLlmClient llm = new MockLlmClient().alwaysFn(req -> List.of(
                new LlmEvent.TextDelta("答"), new LlmEvent.Finish(Message.FINISH_STOP, null)));
        ReducingSpy spy = new ReducingSpy();
        SessionStore store = new InMemorySessionStore();
        EventBus bus = new EventBus();
        List<Events.CompactionStarted> started = new ArrayList<>();
        bus.subscribe(Events.CompactionStarted.class, started::add);

        AgentEngine.RunResult r = engine(llm, store, new ModelLimit(10_000, 0, 2_000), cmp(true), spy, false, bus)
                .run(Ctx.background(), "s1", "x".repeat(20_000));

        assertEquals("natural", r.stopReason());
        assertFalse(spy.calls.isEmpty(), "无 usage 也应靠估算触发压缩");
        assertEquals("pre_check", spy.calls.get(0).reason(), "应由发送前估算预检触发");
        assertTrue(started.stream().anyMatch(s -> s.reason().equals("pre_check")));
        assertNotNull(store.latestEventPayload("s1", "overflow_check"), "预检触线应落 overflow_check 事件");
    }

    /** CTX-03：thinking Phase1 触线 → 先压缩再发后续请求，Phase1 的判定不被丢弃。 */
    @Test
    void thinking_Phase1触线_压缩先于Phase2() {
        MockLlmClient llm = new MockLlmClient()
                .then(new LlmEvent.Finish(Message.FINISH_STOP, new Message.Usage(10_000, 10, 0, 0, 0)))
                .then(new LlmEvent.Finish(Message.FINISH_STOP, new Message.Usage(50, 5, 0, 0, 0)))
                .then(new LlmEvent.Finish(Message.FINISH_STOP, new Message.Usage(50, 5, 0, 0, 0)))
                .alwaysFn(req -> List.of(new LlmEvent.TextDelta("收尾"),
                        new LlmEvent.Finish(Message.FINISH_STOP, new Message.Usage(50, 5, 0, 0, 0))));
        ReducingSpy spy = new ReducingSpy();
        engine(llm, new InMemorySessionStore(), new ModelLimit(12_000, 0, 2_000), cmp(true), spy, true,
                new EventBus()).run(Ctx.background(), "s1", "慢慢想");

        assertEquals(1, spy.calls.size(), "Phase1 触线应触发一次压缩");
        assertEquals("stream_finish", spy.calls.get(0).reason());
        assertEquals(1, spy.llmCallsAtCompact.get(0), "压缩发生时只发过 Phase1 一个请求，Phase2 尚未重发");
        assertTrue(llm.requests().get(0).toolless(), "首个请求应是 Phase1 小黑屋（无工具）");
    }
}
