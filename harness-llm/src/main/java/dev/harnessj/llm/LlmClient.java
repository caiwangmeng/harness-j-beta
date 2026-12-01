package dev.harnessj.llm;

import dev.harnessj.common.LlmDefaults;
import dev.harnessj.ctx.Ctx;
import dev.harnessj.schema.LlmEvent;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.ModelLimit;
import dev.harnessj.schema.ToolDefinition;

import java.util.List;

/**
 * 大脑抽象：统一 LLMEvent 事件流的流式接口。[JC F-03][F-25][详细设计 §3]
 *
 * <p>装饰链：Provider(厂商 HTTP/SSE) → Retrying → CostTracker → 引擎只见本接口。[OC session/llm.ts]
 */
public interface LlmClient {

    /**
     * 发起一轮推理，事件回调在实现线程上顺序投递。
     *
     * @param req tools 为 null 即语义化触发"慢思考小黑屋"（请求不带工具）[JC F-02]
     * @throws LlmException 归类后的错误（供 RetryPolicy 判定是否重试）
     */
    void stream(Ctx ctx, Request req, LlmEventHandler handler) throws LlmException;

    /**
     * 事件消费者。实现须自行保证幂等与顺序。
     */
    @FunctionalInterface
    interface LlmEventHandler {
        void onEvent(LlmEvent event);
    }

    record Request(String model,
                   List<Message> messages,
                   List<ToolDefinition> tools,
                   ModelLimit limit,
                   Options options) {

        public boolean toolless() {
            return tools == null || tools.isEmpty();
        }

        /**
         * maxOutputTokens = min(limit.output, 32k)，同时用于溢出预留。[OC transform.ts:18]
         */
        public int maxOutputTokens() {
            return limit != null ? limit.maxOutputTokens() : LlmDefaults.DEF_MAX_OUTPUT_TOKENS;
        }

        public record Options(Double temperature, Integer topP, List<String> stop, String user) {
            public static Options defaults() {
                return new Options(null, null, null, null);
            }
        }
    }
}
