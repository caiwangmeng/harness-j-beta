package dev.harnessj.event;

/**
 * 引擎在各生命周期节点发布的事件。[JC F-04][OC event-manifest 简化]
 */
public final class Events {

    private Events() {
    }

    public record RunStarted(String sessionId, String workDir, String prompt) implements EventBus.Event {
    }

    public record TurnStarted(String sessionId, int turn, int contextMessageCount) implements EventBus.Event {
    }

    /**
     * 每轮请求的 prompt 组成（字符数）：system / tools schema / history 三段各占多少。
     * 排障"上下文该砍哪一块"时看这个，不用猜。落 event 表，页面/CLI 均可订阅。
     * {@code ratio} = 当前 chars→tokens 动态密度（无余量原值，日志口径）。
     */
    public record PromptBudget(String sessionId, int systemChars, int toolsChars, int historyChars,
                               int messages, double ratio) implements EventBus.Event {
    }

    /**
     * 推理增量。{@code phase} 区分两个来源，UI 据此分开标注：
     * "plan" = 引擎 Phase1 慢思考（我们强制的无工具规划轮，受页面开关控制）；
     * "model" = 模型自己在行动轮吐出的 thinking 块（不受该开关控制）。
     */
    public record ThinkingDelta(String sessionId, String text, String phase) implements EventBus.Event {
        public boolean planned() {
            return "plan".equals(phase);
        }
    }

    public record TextDelta(String sessionId, String text) implements EventBus.Event {
    }

    public record MessageDone(String sessionId, String text) implements EventBus.Event {
    }

    public record ToolCallStarted(String sessionId, String callId, String name,
                                  String argsPreview) implements EventBus.Event {
    }

    public record ToolCallDone(String sessionId, String callId, String name, boolean isError, String outputPreview,
                               boolean intercepted) implements EventBus.Event {
    }

    /**
     * 高危审批请求（Human-in-the-loop 唤醒 UI）。taskId 用 ToolCallID。[JC F-17]
     */
    public record PermissionAsked(String requestId, String sessionId, String tool, String resource, String reason)
            implements EventBus.Event {
    }

    public record PermissionResolved(String requestId, boolean allowed, String mode) implements EventBus.Event {
    }

    /**
     * question 工具：模型向人提问（与审批共用挂起-唤醒底座）。[OC question/index.ts:86-111]
     */
    public record QuestionAsked(String requestId, String sessionId, String questionsJson) implements EventBus.Event {
    }

    public record QuestionReplied(String requestId, boolean rejected) implements EventBus.Event {
    }

    /**
     * todo 全量替换通知（UI 订阅）。[OC SessionTodo.Event.Updated]
     */
    public record TodosUpdated(String sessionId, String todosJson) implements EventBus.Event {
    }

    public record ReminderInjected(String sessionId, String text) implements EventBus.Event {
    }

    public record RetryScheduled(String sessionId, int attempt, long delayMs, String reason) implements EventBus.Event {
    }

    public record ErrorOccurred(String sessionId, String where, String message) implements EventBus.Event {
    }

    public record RunDone(String sessionId, String stopReason, int turns, double totalCost,
                          long inputTokens, long outputTokens, String traceFile) implements EventBus.Event {
    }
}
