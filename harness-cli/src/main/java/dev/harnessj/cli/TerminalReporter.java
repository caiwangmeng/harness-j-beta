package dev.harnessj.cli;

import dev.harnessj.event.EventBus;
import dev.harnessj.event.Events;

/**
 * 终端 Reporter：订阅事件流并着色输出。引擎对输出完全无知（I/O 解耦）。[JC F-04]
 */
public final class TerminalReporter {

    private static final String DIM = "\033[2m";
    private static final String CYAN = "\033[36m";
    private static final String GREEN = "\033[32m";
    private static final String YELLOW = "\033[33m";
    private static final String RED = "\033[31m";
    private static final String BOLD = "\033[1m";
    private static final String RESET = "\033[0m";

    private final EventBus bus;
    private boolean lastWasText;
    private String lastPhase = "";

    public TerminalReporter(EventBus bus) {
        this.bus = bus;
    }

    public void attach() {
        bus.subscribe(Events.TextDelta.class, e -> {
            System.out.print(e.text());
            lastWasText = true;
        });
        bus.subscribe(Events.ThinkingDelta.class, e -> {
            String ph = e.phase() == null ? "model" : e.phase();
            if (!ph.equals(lastPhase)) {
                lastPhase = ph;
                System.out.println("\n" + DIM + ("plan".equals(ph) ? "— 慢思考：无工具规划轮 —" : "— 模型自带推理 —") + RESET);
            }
            if (!lastWasText) System.out.print(DIM + e.text() + RESET);
        });
        bus.subscribe(Events.TurnStarted.class, e -> {
            System.out.println("\n" + DIM + "— turn " + e.turn() + " (ctx=" + e.contextMessageCount() + " msgs)" + RESET);
            lastWasText = false;
        });
        bus.subscribe(Events.ToolCallStarted.class, e -> {
            System.out.println(CYAN + "  ⚙ " + e.name() + RESET + DIM + " " + e.argsPreview() + RESET);
            lastWasText = false;
        });
        bus.subscribe(Events.ToolCallDone.class, e -> {
            System.out.println((e.isError() ? RED + "    ✗" : GREEN + "    ✓") + RESET + DIM + " " + e.outputPreview() + RESET);
            lastWasText = false;
        });
        bus.subscribe(Events.ReminderInjected.class, e -> {
            System.out.println(YELLOW + "  ⚠ reminder 注入(防死循环)" + RESET);
            lastWasText = false;
        });
        bus.subscribe(Events.PermissionAsked.class, e -> {
            System.out.println(YELLOW + BOLD + "  🔒 需人工审批 [" + e.requestId() + "] " + e.tool()
                    + " → " + e.resource() + RESET + " (" + e.reason() + ")");
        });
        bus.subscribe(Events.ErrorOccurred.class, e ->
                System.out.println(RED + "  错误@" + e.where() + ": " + e.message() + RESET));
        bus.subscribe(Events.RunDone.class, e -> {
            System.out.println("\n" + BOLD + "■ 结束" + RESET + " 原因=" + e.stopReason()
                    + " 轮数=" + e.turns() + DIM + String.format(" in=%d out=%d",
                    e.inputTokens(), e.outputTokens()) + RESET);
        });
    }
}
