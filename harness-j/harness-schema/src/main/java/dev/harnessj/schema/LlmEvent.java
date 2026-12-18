package dev.harnessj.schema;

/**
 * 统一 LLM 流事件（F-25）——所有 Provider 归一化后向引擎吐这套事件。
 * [OC packages/llm schema/events.ts:78-206]
 *
 * <p>三段式 start/delta/end；tool 参数在 {@link ToolCallReady} 前不解析、不落库。[OC processor.ts:214-251]
 */
public sealed interface LlmEvent {

    record TextStart() implements LlmEvent {
    }

    record TextDelta(String delta) implements LlmEvent {
    }

    record TextEnd() implements LlmEvent {
    }

    record ReasoningStart() implements LlmEvent {
    }

    record ReasoningDelta(String delta) implements LlmEvent {
    }

    record ReasoningEnd() implements LlmEvent {
    }

    /**
     * 工具名已知、参数仍在拼装。转 PENDING，不解析。
     */
    record ToolInputStart(String callId, String name) implements LlmEvent {
    }

    record ToolInputDelta(String callId, String fragment) implements LlmEvent {
    }

    /**
     * 参数完整 —— 此刻才转 RUNNING 并写最终 input。
     */
    record ToolCallReady(String callId, String name, String argumentsJson) implements LlmEvent {
    }

    record StepFinish(Message.Usage usage) implements LlmEvent {
    }

    /**
     * 本轮结束。finishReason 为 tool-calls 时引擎执行工具后继续。[JC §2.2]
     */
    record Finish(String finishReason, Message.Usage usage) implements LlmEvent {
    }
}
