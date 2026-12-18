package dev.harnessj.engine;

import dev.harnessj.ctx.Ctx;
import dev.harnessj.event.EventBus;
import dev.harnessj.event.Events;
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
 * 事故回归：超大 bash 参数（heredoc）不得打断 Main Loop。
 * 见《自动中断根因定位-20261218》——原 {@code ReminderInjector.CMD_FIELD} 正则使
 * {@code reminders.record(fingerprint(...))} 在 args ≥1650 字符时抛 StackOverflowError，
 * 该 Error 从 observation 回填循环逃逸，实测占最近 19 次 run 中的 10 次，收口形如
 * {@code 原因=error:java.lang.StackOverflowError}，且同批次后续调用只剩半截历史。
 *
 * <p>本测试刻意走<b>真实链路</b>（引擎 + 真 BashTool + 真 ReminderInjector），
 * 而不是只测 fingerprint：要证明的是「整轮不再被打断」+「F2 的兜底没在误报」。
 */
class AgentEngineLongArgsRegressionTest {

    @TempDir
    Path dir;

    /** 复刻现场形态：`cat >> file <<'EOF' …N 行… EOF`，但命令本身无害（只 echo 不落盘）。 */
    private static String hugeArgs(String callId, int kb) {
        StringBuilder body = new StringBuilder("echo '");
        while (body.length() < kb * 1024) body.append("/* 可折叠过程块 .fold{display:none} */ ");
        body.append("' # ").append(callId);
        // JSON 转义：真实 args 由 provider 给出，此处只含单引号与 ASCII，无需额外转义
        return "{\"command\": \"" + body + "\"}";
    }

    private AgentEngine newEngine(MockLlmClient mock, EventBus bus, SessionStore store) {
        ToolRegistry reg = new ToolRegistry(new Truncate(dir.resolve(".harness")));
        reg.register(new BashTool());
        EngineConfig cfg = new EngineConfig("mock", new ModelLimit(200_000, 0, 8_000), dir,
                false, false, 0, 5_000L, false);
        return new AgentEngine(mock, reg, store, new DefaultPermissionEngine(RuleSet.yolo()),
                new ApprovalManager(bus), bus, cfg);
    }

    @Test
    void hugeArgsBatchCompletesWithoutJvmLevelError() {
        EventBus bus = new EventBus();
        SessionStore store = new InMemorySessionStore();
        store.create("s-soe", dir.toString(), "mock");

        // 一轮内两个超大调用（正是当年「后续调用只剩半截历史」的形状）
        MockLlmClient mock = new MockLlmClient()
                .then(new LlmEvent.ToolCallReady("big1", "bash", hugeArgs("big1", 12)),
                        new LlmEvent.ToolCallReady("big2", "bash", hugeArgs("big2", 60)),
                        new LlmEvent.Finish(Message.FINISH_TOOL_CALLS, new Message.Usage(5, 2, 0, 0, 0)))
                .then(new LlmEvent.TextStart(), new LlmEvent.TextDelta("两个大参数调用都跑完了"),
                        new LlmEvent.TextEnd(),
                        new LlmEvent.Finish(Message.FINISH_STOP, new Message.Usage(6, 1, 0, 0, 0)));

        AgentEngine.RunResult r = newEngine(mock, bus, store).run(Ctx.background(), "s-soe", "写 CSS");

        assertFalse(r.stopReason().startsWith("error"),
                "不应再因 JVM 级错误中断，实际=" + r.stopReason());
        assertEquals("natural", r.stopReason());

        List<Message> hist = store.messages("s-soe");
        for (String cid : new String[]{"big1", "big2"}) {
            boolean paired = hist.stream().anyMatch(m -> m.isObservation() && cid.equals(m.toolCallId()));
            assertTrue(paired, cid + " 的 observation 必须回填（事故形态是半截历史）");
        }
        String all = hist.toString();
        assertFalse(all.contains("StackOverflow"), "历史里不应出现栈溢出痕迹");
    }

    @Test
    void manyLargeArgsAcrossTurnsDoNotAbortRun() {
        // 事故会话的真实节奏：连续多轮、每轮几十 KB 的 heredoc（当年每轮都在掷骰子）。
        // 200 万字符级别的极端输入不在此测——它会让单条工具输出直接顶穿上下文水位，
        // 撞进压缩路径，属于另一个议题（见分析文档 §14），与指纹正则无关。
        EventBus bus = new EventBus();
        SessionStore store = new InMemorySessionStore();
        store.create("s-many", dir.toString(), "mock");

        MockLlmClient mock = new MockLlmClient();
        int turns = 6;
        for (int i = 1; i <= turns; i++) {
            mock.then(new LlmEvent.ToolCallReady("t" + i, "bash", hugeArgs("t" + i, 30)),
                    new LlmEvent.Finish(Message.FINISH_TOOL_CALLS, new Message.Usage(5, 2, 0, 0, 0)));
        }
        mock.then(new LlmEvent.TextStart(), new LlmEvent.TextDelta("全部完成"), new LlmEvent.TextEnd(),
                new LlmEvent.Finish(Message.FINISH_STOP, new Message.Usage(6, 1, 0, 0, 0)));

        long t0 = System.currentTimeMillis();
        AgentEngine.RunResult r = newEngine(mock, bus, store).run(Ctx.background(), "s-many", "连续大参数");
        long ms = System.currentTimeMillis() - t0;

        assertFalse(r.stopReason().startsWith("error"), "实际=" + r.stopReason());
        assertEquals("natural", r.stopReason());
        assertEquals(turns + 1, r.turns(), "6 轮工具 + 1 轮收尾都应跑完");
        assertTrue(ms < 30_000, "不应因正则拖慢，耗时=" + ms + "ms");

        List<Message> hist = store.messages("s-many");
        for (int i = 1; i <= turns; i++) {
            final String cid = "t" + i;
            assertTrue(hist.stream().anyMatch(m -> m.isObservation() && cid.equals(m.toolCallId())),
                    cid + " 应有 observation（事故形态是半截历史）");
        }
    }

    @Test
    void noErrorOccurredEventForLargeArgs() {
        // 当年页面上的唯一线索是 TerminalReporter 打的那行「错误@loop: java.lang.StackOverflowError」，
        // 它来自 Events.ErrorOccurred。订阅该事件即等价于「用户可见的异常中断」，
        // 比捕获 stderr 可靠（日志走 log4j2 appender，不经 System.err）。
        EventBus bus = new EventBus();
        List<String> errors = new java.util.concurrent.CopyOnWriteArrayList<>();
        bus.subscribe(Events.ErrorOccurred.class, e ->
                errors.add(e.where() + ":" + e.message()));
        SessionStore store = new InMemorySessionStore();
        store.create("s-guard", dir.toString(), "mock");

        MockLlmClient mock = new MockLlmClient()
                .then(new LlmEvent.ToolCallReady("g1", "bash", hugeArgs("g1", 40)),
                        new LlmEvent.Finish(Message.FINISH_TOOL_CALLS, new Message.Usage(5, 2, 0, 0, 0)))
                .then(new LlmEvent.TextStart(), new LlmEvent.TextDelta("好"), new LlmEvent.TextEnd(),
                        new LlmEvent.Finish(Message.FINISH_STOP, new Message.Usage(1, 1, 0, 0, 0)));

        AgentEngine.RunResult r = newEngine(mock, bus, store).run(Ctx.background(), "s-guard", "大参数");

        assertEquals("natural", r.stopReason());
        assertTrue(errors.isEmpty(), "不应有任何用户可见的引擎错误，实际=" + errors);
    }
}
