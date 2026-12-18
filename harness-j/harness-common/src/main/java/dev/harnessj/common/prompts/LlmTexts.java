package dev.harnessj.common.prompts;

/**
 * 进入 LLM 上下文的占位/注入文本（非角色 prompt，但会发给模型）。
 */
public final class LlmTexts {

    /** tool_result 空内容占位。 */
    public static final String EMPTY_OBSERVATION = "(empty)";
    /** 空 assistant block 兜底。 */
    public static final String NO_CONTENT = "(no content)";
    /** 工具参数兜底 JSON。 */
    public static final String EMPTY_ARGS = "{}";
    /** 中断观察结果文本。[HistoryFlattener.INTERRUPTED] */
    public static final String INTERRUPTED = "[Tool execution was interrupted]";
    /** prune 渲染占位。[HistoryFlattener.PRUNED] */
    public static final String PRUNED = "[Old tool result content cleared]";
    /** 中断合成 observation 的 ERROR 前缀。 */
    public static final String ERROR_PREFIX = "ERROR:";
    /** mock 脚本耗尽兜底文本。 */
    public static final String MOCK_SCRIPT_EXHAUSTED = "(mock 脚本耗尽，结束)";
    /** MCP 图片丢弃占位。 */
    public static final String IMAGE_OMITTED = "[image omitted]";
    /** MCP 无文本输出占位。 */
    public static final String MCP_NO_TEXT = "(mcp 无文本输出)";
    /** MCP 错误前缀。 */
    public static final String MCP_ERROR_PREFIX = "mcp error: ";
    /** MCP 流结束。 */
    public static final String MCP_STREAM_END = "mcp: stream ended";

    private LlmTexts() {
    }
}
