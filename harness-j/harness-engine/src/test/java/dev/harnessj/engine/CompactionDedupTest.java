package dev.harnessj.engine;

import dev.harnessj.context.SummaryCompactor;
import dev.harnessj.ctx.Ctx;
import dev.harnessj.event.EventBus;
import dev.harnessj.event.Events;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.ModelLimit;
import dev.harnessj.store.InMemorySessionStore;
import dev.harnessj.store.SessionStore;
import dev.harnessj.store.Task;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * S6 的两层防连挤：入队去重（{@code request}）+ 执行前复测（{@code drain}→{@code stale}）。
 *
 * <p>这是本次拆分里<b>唯一的行为变更</b>（其余步骤都是搬家），所以必须单独有测试：
 * 只靠"原有 68 条没变红"证明不了新逻辑真生效 —— 去重不生效时旧测试照样过（它们各只触发一次）。
 *
 * <p>直接构造 {@link CompactionCoordinator}（不经引擎）是刻意的：要断言的是"同 auto 第二条不入队"
 * 这类队列层行为，走引擎就得凑齐 store+registry+LLM 脚本，且会被预检/退出条件干扰，测不出焦点。
 */
class CompactionDedupTest {

    private final Path dir = Path.of(System.getProperty("java.io.tmpdir"));

    /** 只记录被调用的假摘要服务：断言"执行了几次"就够了，不需要真压缩。 */
    private static final class Spy implements SummaryCompactor.CompactionService {
        final List<Task.Compaction> calls = new ArrayList<>();

        @Override
        public void compact(Ctx ctx, String sessionId, Task.Compaction task) {
            calls.add(task);
        }
    }

    /** Hooks 的测试替身：给一个水位很低的小视图（复测必判 UNDER → stale）。 */
    private static final class FakeHooks implements CompactionCoordinator.Hooks {
        @Override
        public List<Message> view(String sessionId) {
            return List.of(Message.assistant("a1").withFinish(Message.FINISH_STOP,
                    new Message.Usage(100, 0, 0, 0, 0)));
        }

        @Override
        public List<dev.harnessj.schema.ToolDefinition> visibleTools() {
            return List.of();
        }

        @Override
        public void runSubtask(Ctx ctx, String sessionId, Task.Subtask st) {
        }

        @Override
        public void recordInjection(String sessionId, int turn, String kind, String tool, String msg, String text) {
        }
    }

    private SessionStore store;
    private EventBus bus;

    private CompactionCoordinator coordinator(SummaryCompactor.CompactionService svc) {
        store = new InMemorySessionStore();
        store.create("s1", dir.toString(), "mock");
        bus = new EventBus();
        EngineConfig cfg = new EngineConfig("mock", new ModelLimit(200_000, 0, 8_000), dir,
                false, false, 6, 1_000L, true, EngineConfig.Compaction.defaults());
        return new CompactionCoordinator(store, bus, new WindowGauge(store, bus, cfg), cfg, svc, new FakeHooks());
    }

    /** 三触发点连挤的根因场景：同 auto 的第二、第三条不该再进队列。 */
    @Test
    void 同auto的重复触发只入队一次() {
        CompactionCoordinator c = coordinator(new Spy());
        c.request(Ctx.background(), "s1", "pre_check", true, false, null, 0L, 1);
        c.request(Ctx.background(), "s1", "stream_finish", true, true, null, 0L, 1);
        c.request(Ctx.background(), "s1", "provider_413", true, true, null, 0L, 2);

        List<Task> pending = store.peekTasks("s1");
        assertEquals(1, pending.size(), "三条 auto=true 触发应归并成一条（搬移前会攒成三条→跑三遍 LLM 摘要）");
        Task.Compaction only = (Task.Compaction) pending.get(0);
        assertEquals("pre_check", only.reason(), "保留首条，后来的预测性触发被吸收");
        assertEquals(1, store.recentEventPayloads("s1", "compaction_start", 10).size(),
                "compaction_start 只应有一条（去重发生在入队前）");
    }

    /** 手动压缩不得被自动任务挤掉（点3 里"全局只留一条"那个方案的否决理由）。 */
    @Test
    void 手动任务不被自动任务归并() {
        CompactionCoordinator c = coordinator(new Spy());
        c.request(Ctx.background(), "s1", "pre_check", true, false, null, 0L, 1);
        c.request(Ctx.background(), "s1", "manual", false, false, null, 0L, 1);

        assertEquals(2, store.peekTasks("s1").size(),
                "auto 与 manual 的紧迫度不同（前者可 skip、后者是用户明确意愿），必须各自保留");
    }

    /** 去重命中要留痕：否则事后看队列根本不知道被吸收过几次。 */
    @Test
    void 归并命中落事件留痕() {
        CompactionCoordinator c = coordinator(new Spy());
        c.request(Ctx.background(), "s1", "pre_check", true, false, null, 0L, 1);
        c.request(Ctx.background(), "s1", "provider_413", true, true, null, 0L, 2);

        List<String> dedup = store.recentEventPayloads("s1", "compaction_dedup", 10);
        assertEquals(1, dedup.size(), "被吞掉那条必须留痕（provider_413 是硬证据，静默吸收等于丢线索）");
        assertTrue(dedup.get(0).contains("provider_413"), "留痕要写明被吸收的是哪个 reason");
    }

    /** 复测只在 pre_check 且非 overflow 时生效，且判 UNDER 走 skip 而非执行。 */
    @Test
    void 复测只拦预测性触发_执行前skip() throws Exception {
        Spy spy = new Spy();
        CompactionCoordinator c = coordinator(spy);

        // 队列里塞一条 pre_check（不经 request，避开去重对入队的干扰）
        Task.Compaction predicted = new Task.Compaction("t1", true, false, "pre_check");
        // 手动那条：即便视图水位很低也必须执行（用户意愿）
        Task.Compaction manual = new Task.Compaction("t2", false, false, "manual");
        c.drain(Ctx.background(), "s1", List.of(predicted, manual));

        assertEquals(1, spy.calls.size(), "FakeHooks 给的是低水位视图 → pre_check 应被 skip，只剩 manual 执行");
        assertEquals("manual", spy.calls.get(0).reason());

        List<String> skipped = store.recentEventPayloads("s1", "compaction_stale_skip", 10);
        assertEquals(1, skipped.size(), "skip 必须留痕（EXECUTED/SKIPPED 计数是决定要不要回补 seq 的唯一依据）");
        assertTrue(skipped.get(0).contains("recheck_under"));

        assertTrue(store.peekTasks("s1").isEmpty(), "skip 也要出队，否则这条每轮都撞上、永久占着队列");
    }

    /** 硬证据型触发（provider_413）永不复测 —— 曾被误纳入，导致实测溢出被估算推翻。 */
    @Test
    void 实测溢出型触发不被复测吞掉() throws Exception {
        Spy spy = new Spy();
        CompactionCoordinator c = coordinator(spy);
        c.drain(Ctx.background(), "s1",
                List.of(new Task.Compaction("t1", true, true, "provider_413"),
                        new Task.Compaction("t2", true, true, "stream_finish")));

        assertEquals(2, spy.calls.size(),
                "overflow=true 的两类都是实测证据，估算口径没资格推翻（Phase1 触线走 stream_finish，"
                        + "吞掉就等于页面显示已压而 provider 下轮照样 413）");
        assertEquals(0, store.recentEventPayloads("s1", "compaction_stale_skip", 10).size());
    }

    /** 取消语义：抛出且不把任务标 DONE（下次 run 还会重放）。 */
    @Test
    void 取消时任务留在队列不标完成() throws Exception {
        Spy spy = new Spy();
        CompactionCoordinator c = coordinator(spy);
        Ctx cancelled = Ctx.background();
        cancelled.cancel("用户停止");
        // 先真入队：本测断言的是"取消时不出队"，不入队就没得可留（上一版漏了这步，断言恒假）
        store.enqueueTask("s1", new Task.Compaction("t1", true, true, "provider_413"));

        try {
            c.drain(cancelled, "s1", List.of(new Task.Compaction("t1", true, true, "provider_413")));
            throw new AssertionError("已取消的 ctx 必须抛出，而不是静默跑完压缩");
        } catch (Ctx.CancelledException expected) {
            // 正确路径
        }
        assertTrue(spy.calls.isEmpty(), "已取消就不该执行压缩");
        assertEquals(1, store.peekTasks("s1").size(), "取消时不得 completeTask：崩溃/停止后仍要重放（Task 的既定语义）");
    }
}
