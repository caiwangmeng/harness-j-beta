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
    private static final String MAGENTA = "\033[35m";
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
        // 压缩会改变模型看到的内容，必须让用户当场知道（细节目表在日志/trace 里）。
        bus.subscribe(Events.CompactionStarted.class, e ->
                System.out.println(MAGENTA + "  ◐ 上下文压缩" + RESET + DIM + " 触发=" + e.reason()
                        + " prompt=" + e.promptTokens() + "/" + e.watermark()
                        + " 水位比=" + (e.watermark() > 0
                        ? String.format("%.0f%%", e.promptTokens() * 100.0 / e.watermark()) : "?")
                        + " 消息=" + e.messages() + RESET));
        bus.subscribe(Events.CompactionFinished.class, e ->
                System.out.println((e.ok() ? GREEN + "  ✓ 压缩完成" : RED + "  ✗ 压缩失败") + RESET + DIM
                        + " " + e.ms() + "ms 丢弃≈" + e.droppedMessages() + " 条"
                        + (e.error() == null ? "" : " " + e.error()) + RESET));
        bus.subscribe(Events.ViewShaped.class, e ->
                System.out.println(DIM + "  ◌ 视图整形：掩码 " + e.maskedMessages() + " 条（水位 "
                        + e.watermarkTokens() + " tokens）" + RESET));
        bus.subscribe(Events.RunDone.class, e -> {
            // 步数（= 本次 run 里真实 LLM 调用次数），与页面顶栏/IM 同口径；
            // 原先写「轮数」，而 config.maxTurns 的中文提示也叫轮数，两个"轮"不是同一件事。
            System.out.println("\n" + BOLD + "■ 结束" + RESET + " 原因=" + e.stopReason()
                    + " 步数=" + e.turns() + DIM + String.format(" in=%d out=%d",
                    e.inputTokens(), e.outputTokens()) + RESET);
        });
    }
}
