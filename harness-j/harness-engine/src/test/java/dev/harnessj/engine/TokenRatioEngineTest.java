package dev.harnessj.engine;

import dev.harnessj.common.ContextDefaults;
import dev.harnessj.context.Overflow;
import dev.harnessj.ctx.Ctx;
import dev.harnessj.event.EventBus;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 动态 Tokenizer 端到端：采样落 session meta（重启不回落）+ 增量把水位顶过线时发送前触发压缩。
 */
class TokenRatioEngineTest {

    @TempDir
    Path dir;

    /** 记录压缩任务的假摘要服务；顺带落一条 summary assistant 把水位线拉下来（模拟真压缩成功）。 */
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

    /** 固定体积输出工具，用于制造"发送前新增字符"。 */
    private static final class BlobTool implements BaseTool {
        private final int size;

        BlobTool(int size) {
            this.size = size;
        }

        @Override
        public String name() {
            return "blob";
        }

        @Override
        public boolean readOnly() {
            return true;
        }

        @Override
        public ToolDefinition definition() {
            return new ToolDefinition(name(), "big output", "{\"type\":\"object\"}");
        }

        @Override
        public ToolOutput execute(Context ctx) {
            return ToolOutput.ok("x".repeat(size));
        }
    }

    private ToolRegistry registry(BaseTool... tools) {
        ToolRegistry reg = new ToolRegistry(new Truncate(dir.resolve(".harness")));
        for (BaseTool t : tools) reg.register(t);
        return reg;
    }

    private AgentEngine engine(MockLlmClient llm, SessionStore store, ModelLimit limit,
                               EngineConfig.Compaction cmp, Spy spy, BaseTool... tools) {
        store.create("s1", dir.toString(), "mock");
        if (spy != null) spy.store = store;
        EventBus bus = new EventBus();
        EngineConfig cfg = new EngineConfig("mock", limit, dir, false, false, 6, 1_000L, false, cmp);
        return new AgentEngine(llm, registry(tools), store, new DefaultPermissionEngine(RuleSet.yolo()),
                new ApprovalManager(bus), bus, cfg, SnapshotHook.noop(), spy);
    }

    private static EngineConfig.Compaction cmp(boolean auto) {
        return new EngineConfig.Compaction(auto, 0, ContextDefaults.DEF_PRUNE_PROTECT_TOKENS, false, 0.0, 0,
                ContextDefaults.DEF_TAIL_BUDGET_RATIO, ContextDefaults.DEF_TAIL_CEILING_RATIO, 0, 0,
                ContextDefaults.DEF_VIEW_WATERMARK_RATIO, ContextDefaults.DEF_VIEW_PROTECT_TURNS,
                ContextDefaults.DEF_PRUNE_PROTECT_RATIO);
    }

    @Test
    void 采样落盘_新引擎从meta续算不回落05() {
        SessionStore store = new InMemorySessionStore();
        ModelLimit limit = new ModelLimit(200_000, 0, 2_000);
        MockLlmClient llm1 = new MockLlmClient().then(
                new LlmEvent.TextDelta("答"), new LlmEvent.Finish(Message.FINISH_STOP,
                new Message.Usage(1_000, 50, 0, 0, 0)));
        engine(llm1, store, limit, cmp(false), null).run(Ctx.background(), "s1", "y".repeat(600));

        double[] st1 = store.loadRatioState("s1");
        assertNotNull(st1, "首个有效样本应落 session meta");
        // S_t = 先验10000×0.8 + promptTokens(1000+0+0) = 9000
        assertEquals(9_000, st1[0], 1e-6);
        assertTrue(st1[1] > 16_000, "S_c = 先验20000×0.8 + promptChars");

        // 换引擎实例（模拟进程重启），同 store 续算：S_t = 9000×0.8 + 2000 = 9200，绝不回落冷启动。
        MockLlmClient llm2 = new MockLlmClient().then(
                new LlmEvent.TextDelta("再答"), new LlmEvent.Finish(Message.FINISH_STOP,
                new Message.Usage(2_000, 30, 0, 0, 0)));
        engine(llm2, store, limit, cmp(false), null).run(Ctx.background(), "s1", "z".repeat(600));

        double[] st2 = store.loadRatioState("s1");
        assertEquals(9_200, st2[0], 1e-6, "由 meta 水合续算");
    }

    @Test
    void 纯usage未溢出但增量顶线_发送前触发压缩() {
        // usable = 12000 - reserved(2000) = 10000；turn1 promptTokens=8500 < 10000（旧 total 口径同样不触发）。
        ModelLimit limit = new ModelLimit(12_000, 0, 2_000);
        assertEquals(10_000, Overflow.usableTokens(limit, limit.maxOutputTokens(), 0, 0.0));
        assertTrue(8_500 < Overflow.usableTokens(limit, limit.maxOutputTokens(), 0, 0.0),
                "实测 prompt 本身不溢出，触发只可能来自增量");

        MockLlmClient llm = new MockLlmClient()
                .then(new LlmEvent.ToolCallReady("c1", "blob", "{}"),
                        new LlmEvent.Finish(Message.FINISH_TOOL_CALLS, new Message.Usage(8_500, 10, 0, 0, 0)))
                .alwaysFn(req -> List.of(new LlmEvent.TextDelta("收尾"),
                        new LlmEvent.Finish(Message.FINISH_STOP, new Message.Usage(50, 5, 0, 0, 0))));
        Spy spy = new Spy();
        // blob 输出 3000 字符：发送前 delta≈3006（锚点重放 6 + 观测 3000）→ ×0.5×1.15≈1729 → 8500+1729 ≥ 10000。
        engine(llm, new InMemorySessionStore(), limit, cmp(true), spy, new BlobTool(3_000))
                .run(Ctx.background(), "s1", "来个大输出");

        assertEquals(1, spy.calls.size(), "增量把水位顶过线应触发一次发送前压缩");
        assertTrue(spy.calls.get(0).auto());
        // overflow=false 说明来自发送前预检（非流内 usage 判定），即动态 ratio 增量的功劳。
        assertTrue(!spy.calls.get(0).overflow(), "应由发送前增量预检触发，而非流内 usage 判定");
    }
}
