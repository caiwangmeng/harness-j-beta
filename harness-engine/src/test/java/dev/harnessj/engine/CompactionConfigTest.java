package dev.harnessj.engine;

import dev.harnessj.common.ContextDefaults;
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
import dev.harnessj.snapshot.SnapshotHook;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * harness.json 的 compaction 节是否真的驱动引擎：auto 开关、手动 compactNow（prune 走同字段，装配层已接）。
 */
class CompactionConfigTest {

    @TempDir
    Path dir;

    /** 记录压缩任务，并像真摘要那样落一条 summary assistant（把水位线拉下来，避免反复触发）。 */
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

    private AgentEngine engine(MockLlmClient llm, EngineConfig.Compaction cmp, Spy spy) {
        SessionStore store = new InMemorySessionStore();
        store.create("s1", dir.toString(), "mock");
        spy.store = store;
        ToolRegistry reg = new ToolRegistry(new Truncate(dir.resolve(".harness")));
        reg.register(new BashTool());
        EngineConfig cfg = new EngineConfig("mock", new ModelLimit(10_000, 0, 2_000), dir,
                false, false, 3, 1_000L, false, cmp);
        EventBus bus = new EventBus();
        return new AgentEngine(llm, reg, store, new DefaultPermissionEngine(RuleSet.yolo()),
                new ApprovalManager(bus), bus, cfg, SnapshotHook.noop(), spy);
    }

    /** 一轮：工具调用 + 9010 tokens（context=10000、默认预留 2000 → 已溢出）；脚本耗尽后文本收尾。 */
    private static MockLlmClient oneOverflowTurn() {
        return new MockLlmClient()
                .then(new LlmEvent.ToolCallReady("c1", "bash", "{\"command\":\"echo hi\"}"),
                        new LlmEvent.Finish(Message.FINISH_TOOL_CALLS, new Message.Usage(9_000, 10, 0, 0, 0)))
                .alwaysFn(req -> List.of(new LlmEvent.TextDelta("收尾"),
                        new LlmEvent.Finish(Message.FINISH_STOP, new Message.Usage(50, 5, 0, 0, 0))));
    }

    private static EngineConfig.Compaction cmp(boolean auto) {
        return new EngineConfig.Compaction(auto, 0, ContextDefaults.DEF_PRUNE_PROTECT_TOKENS, false, 0.0, 0,
                ContextDefaults.DEF_TAIL_BUDGET_RATIO, ContextDefaults.DEF_TAIL_CEILING_RATIO, 0, 0,
                ContextDefaults.DEF_VIEW_WATERMARK_RATIO, ContextDefaults.DEF_VIEW_PROTECT_TURNS,
                ContextDefaults.DEF_PRUNE_PROTECT_RATIO);
    }

    @Test
    void auto开启时溢出会排队压缩任务() {
        Spy spy = new Spy();
        engine(oneOverflowTurn(), cmp(true), spy).run(Ctx.background(), "s1", "跑个 echo");
        assertEquals(1, spy.calls.size(), "auto=true 且溢出时应触发一次摘要压缩");
        assertTrue(spy.calls.get(0).auto());
    }

    @Test
    void auto关闭时不自动压缩但手动入口可用() throws Exception {
        Spy spy = new Spy();
        AgentEngine e = engine(oneOverflowTurn(), cmp(false), spy);
        e.run(Ctx.background(), "s1", "跑个 echo");
        assertEquals(0, spy.calls.size(), "auto=false 不应自动压缩");

        e.compactNow(Ctx.background(), "s1");
        assertEquals(1, spy.calls.size(), "compactNow 应就地执行一次");
        assertTrue(!spy.calls.get(0).auto(), "手动压缩标记 auto=false");
    }

    @Test
    void viewWatermark按usable比例且含绝对下限() {
        var cmp = EngineConfig.Compaction.defaults();          // view_watermark_ratio=0.30, 下限 12000
        // context=200000, output=2000 → reserved=min(40000,2000)=2000 → usable=198000 → ×0.30=59400。
        assertEquals(59_400, cmp.viewWatermark(new ModelLimit(200_000, 0, 2_000)));
        // 极小窗口 usable×0.3 < 12000 → 夹到下限。
        assertEquals(12_000, cmp.viewWatermark(new ModelLimit(30_000, 0, 2_000)));
        // 比例可配：ratio=0.5 → 198000×0.5=99000。
        var c5 = new EngineConfig.Compaction(true, 0, ContextDefaults.DEF_PRUNE_PROTECT_TOKENS, true,
                0.6, 2, 0.1, 0.2, 0, 0, 0.5, 2, ContextDefaults.DEF_PRUNE_PROTECT_RATIO);
        assertEquals(99_000, c5.viewWatermark(new ModelLimit(200_000, 0, 2_000)));
    }

    @Test
    void pruneProtect按usable比例且绝对值优先() {
        // 默认：preserveRecentTokens=0（不覆盖）→ usable×0.2。200k usable=198000 → 39600。
        var d = EngineConfig.Compaction.defaults();
        assertEquals(39_600, d.pruneProtect(new ModelLimit(200_000, 0, 2_000)));
        // 绝对值优先：preserveRecentTokens=40000 → 直接用，不走比例。
        var abs = new EngineConfig.Compaction(true, 0, 40_000, true, 0.6, 2, 0.1, 0.2, 0, 0, 0.3, 2, 0.2);
        assertEquals(40_000, abs.pruneProtect(new ModelLimit(200_000, 0, 2_000)));
    }
}
