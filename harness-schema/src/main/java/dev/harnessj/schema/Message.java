package dev.harnessj.schema;

import java.util.List;

/**
 * 统一消息模型 —— 全系统唯一"通用语言"，Provider/Tools/Engine/Store 只依赖它。[JC §1][OC schema/src/v1/session.ts]
 *
 * <p>关键约束：
 * <ul>
 *   <li>工具结果没有独立角色：包装为 {@code Role=USER + toolCallId}，兼容各模型 API。[JC]</li>
 *   <li>id 单调递增（{@link Ids}），压缩重排后仍可按 id 取 latest，而非数组位置。[OC prompt.ts:1096]</li>
 *   <li>summary=true 标记"压缩摘要消息"；synthetic Part 落库但渲染请求时可剔除。[OC]</li>
 * </ul>
 */
public record Message(String id, Role role, String toolCallId, List<Part> parts,
                      Usage usage, String finishReason, boolean summary, long createdAt) {

    /**
     * 退出原因常量：与 OpenAI 兼容语义对齐。[JC §2.3]
     */
    public static final String FINISH_STOP = "stop";
    public static final String FINISH_TOOL_CALLS = "tool-calls";

    public static Message system(String id, String text) {
        return new Message(id, Role.SYSTEM, null, List.of(new Part.Text(text, false)), null, null, false, now());
    }

    public static Message user(String id, String text) {
        return new Message(id, Role.USER, null, List.of(new Part.Text(text, false)), null, null, false, now());
    }

    /**
     * 工具观察结果：USER 角色 + toolCallId 回填，维系推理链。[JC §1]
     */
    public static Message observation(String id, String toolCallId, String output) {
        return new Message(id, Role.USER, toolCallId, List.of(new Part.Text(output, false)), null, null, false, now());
    }

    // ---------- 工厂 ----------

    /**
     * 空的 assistant 消息行——先落库、part 增量补充（持久化优先）。[OC prompt.ts:1186]
     */
    public static Message assistant(String id) {
        return new Message(id, Role.ASSISTANT, null, List.of(), null, null, false, now());
    }

    private static long now() {
        return System.currentTimeMillis();
    }

    public boolean isObservation() {
        return role == Role.USER && toolCallId != null;
    }

    public String text() {
        StringBuilder sb = new StringBuilder();
        for (Part p : parts) {
            if (p instanceof Part.Text t && !t.synthetic()) {
                if (!sb.isEmpty()) sb.append('\n');
                sb.append(t.text());
            }
        }
        return sb.toString();
    }

    // ---------- 视图辅助 ----------

    public List<Part.ToolCallPart> toolCalls() {
        return parts.stream().filter(p -> p instanceof Part.ToolCallPart).map(Part.ToolCallPart.class::cast).toList();
    }

    /**
     * 是否存在未终结（pending/running）的 tool call —— 退出条件三校验之一。[OC prompt.ts:1111-1130]
     */
    public boolean hasUnresolvedTools() {
        return toolCalls().stream().anyMatch(p -> !p.state().terminal());
    }

    public Message withParts(List<Part> newParts) {
        return new Message(id, role, toolCallId, newParts, usage, finishReason, summary, createdAt);
    }

    public Message withFinish(String reason, Usage u) {
        return new Message(id, role, toolCallId, parts, u == null ? usage : u, reason, summary, createdAt);
    }

    public enum Role {SYSTEM, USER, ASSISTANT}

    public record Usage(int input, int output, int reasoning, int cacheRead, int cacheWrite) {
        public static final Usage ZERO = new Usage(0, 0, 0, 0, 0);

        /**
         * 本次请求完整 prompt 占用 = 未缓存输入 + 缓存读 + 缓存写（不含 output/reasoning）。
         * 与动态 Tokenizer 采样分子同口径，也是溢出判定的正确基线：reasoning 不回放进
         * 后续 body，output 将以"锚点重放"身份计入增量——基线重复含它们即双计。
         */
        public long promptTokens() {
            return (long) input + cacheRead + cacheWrite;
        }

        /**
         * 上下文占用估算总量。[OC overflow.ts:31]
         */
        public int total() {
            return input + output + reasoning + cacheRead + cacheWrite;
        }
    }

    /**
     * ToolCall.arguments 保持原始 JSON 延迟解析，Main Loop 对工具细节完全无知。[JC 约束2]
     */
    public record ToolCallRef(String id, String name, String rawArguments) {
    }
}
