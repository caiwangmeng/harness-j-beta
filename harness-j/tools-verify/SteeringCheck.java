import dev.harnessj.ctx.Ctx;
import dev.harnessj.engine.*;
import dev.harnessj.event.EventBus;
import dev.harnessj.llm.*;
import dev.harnessj.permission.*;
import dev.harnessj.schema.*;
import dev.harnessj.store.*;
import dev.harnessj.tool.*;
import dev.harnessj.tool.builtin.*;

import java.nio.file.*;
import java.util.List;

/**
 * 验证"响应式交互"：运行中注入→下一轮转向；中断→安全落库→续跑。
 */
public class SteeringCheck {
    static int fail = 0;

    static void ok(boolean c, String m) {
        System.out.println((c ? "  PASS " : "  FAIL ") + m);
        if (!c) fail++;
    }


    public static void main(String[] a) throws Exception {
        Path dir = Files.createTempDirectory("steer");

        // ── 场景A：运行中注入新指令，引擎下一轮"看到"并据此转向 ──
        EventBus busA = new EventBus();
        SessionStore stA = new InMemorySessionStore();
        stA.create("sa", dir.toString(), "m");
        // 脚本：没见到"换方向"就一直跑 bash；见到即文本收尾
        MockLlmClient mA = new MockLlmClient().alwaysFn(req -> {
            boolean seen = req.messages().stream().anyMatch(m -> m.text().contains("换方向"));
            return seen
                    ? List.of(new LlmEvent.TextDelta("已转向新指令"), new LlmEvent.Finish(Message.FINISH_STOP, Message.Usage.ZERO))
                    : List.of(new LlmEvent.ToolCallReady("c" + System.nanoTime(), "bash", "{\"command\":\"echo work\"}"),
                    new LlmEvent.Finish(Message.FINISH_TOOL_CALLS, Message.Usage.ZERO));
        });
        var engA = new AgentEngine(mA, baseReg(dir), stA, new DefaultPermissionEngine(RuleSet.yolo()),
                new ApprovalManager(busA), busA,
                new EngineConfig("m", new ModelLimit(200_000, 0, 8_000), dir, false, false, 0, 5_000, false));
        Ctx ctxA = Ctx.background();
        var runA = Thread.ofVirtual().start(() -> engA.run(ctxA, "sa", "开始干活"));
        while (mA.requests().size() < 2) Thread.sleep(20);          // 确认任务在跑
        stA.appendMessage("sa", Message.user(Ids.next(), "停，换方向！"));  // ← 运行中注入
        runA.join();
        boolean providerSaw = mA.requests().stream().skip(1)
                .anyMatch(r -> r.messages().stream().anyMatch(m -> m.text().contains("换方向")));
        boolean turned = stA.messages("sa").stream().anyMatch(m -> m.text().contains("已转向新指令"));
        ok(providerSaw && turned, "运行中注入 → 下一轮 Provider 可见并转向");

        // ── 场景B：中断当前任务 → 状态安全 → 同会话续跑 ──
        EventBus busB = new EventBus();
        SessionStore stB = new InMemorySessionStore();
        stB.create("sb", dir.toString(), "m");
        MockLlmClient mB = new MockLlmClient().alwaysFn(req -> {
            boolean stop = req.messages().stream().anyMatch(m -> m.text().contains("RESUME-SIGNAL"));
            return stop
                    ? List.of(new LlmEvent.TextDelta("收尾完成"), new LlmEvent.Finish(Message.FINISH_STOP, Message.Usage.ZERO))
                    : List.of(new LlmEvent.ToolCallReady("d" + System.nanoTime(), "bash", "{\"command\":\"echo step\"}"),
                    new LlmEvent.Finish(Message.FINISH_TOOL_CALLS, Message.Usage.ZERO));
        });
        var engB = new AgentEngine(mB, baseReg(dir), stB, new DefaultPermissionEngine(RuleSet.yolo()),
                new ApprovalManager(busB), busB,
                new EngineConfig("m", new ModelLimit(200_000, 0, 8_000), dir, false, false, 0, 5_000, false));
        Ctx ctxB = Ctx.background();
        var runB = Thread.ofVirtual().start(() -> engB.run(ctxB, "sb", "长跑任务"));
        while (mB.requests().size() < 2) Thread.sleep(20);
        ctxB.cancel("user-stop");                                    // ← Ctrl+C 等价
        runB.join();
        int sizeAtStop = stB.messages("sb").size();
        boolean noUnresolvedNow = stB.messages("sb").stream().noneMatch(Message::hasUnresolvedTools);
        // 续跑：注入收尾信号后 run(null)
        stB.appendMessage("sb", Message.user(Ids.next(), "RESUME-SIGNAL"));
        var r2 = engB.run(Ctx.background(), "sb", null);
        boolean noUnresolvedAfter = stB.messages("sb").stream().noneMatch(Message::hasUnresolvedTools);
        ok(r2.stopReason().equals("natural") && noUnresolvedNow && noUnresolvedAfter
                        && stB.messages("sb").size() > sizeAtStop,
                "中断安全 + 同会话续跑至自然收尾（未回填工具数为 0）");

        System.out.println(fail == 0 ? "\nSTEERING+INTERRUPT PASS" : "\n" + fail + " FAILED");
        System.exit(fail == 0 ? 0 : 1);
    }

    static ToolRegistry baseReg(Path dir) {
        ToolRegistry r = new ToolRegistry(new Truncate(dir.resolve(".harness")));
        r.register(new BashTool());
        r.register(new ReadTool());
        return r;
    }
}
