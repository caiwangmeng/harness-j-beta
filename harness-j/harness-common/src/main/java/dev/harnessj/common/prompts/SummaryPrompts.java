package dev.harnessj.common.prompts;

/**
 * 上下文摘要（SummaryCompactor）相关提示词。
 */
public final class SummaryPrompts {

    /** 摘要引擎 system prompt。 */
    public static final String SYSTEM = """
            你是上下文摘要引擎（anchored context summarization assistant）。把对话压缩为固定模板的进展纪要：
            ## Goal / ## Constraints & Preferences / ## Progress(Done|In Progress|Blocked) /
            ## Key Decisions / ## Next Steps / ## Critical Context / ## Relevant Files
            不复述对话、不提及压缩本身；给出下一步行动所需的全部锚点。中文输出。""";

    /** 增量合并：previous-summary 开标签。 */
    public static final String PREV_SUMMARY_OPEN = "<previous-summary>\n";
    /** 增量合并：previous-summary 闭标签 + 指令。 */
    public static final String PREV_SUMMARY_CLOSE_AND_instr =
            "\n</previous-summary>\n\n以下是其后发生的对话，请增量合并出最新摘要（去除过时项）：\n";
    /** 首次摘要指令。 */
    public static final String FIRST_SUMMARY_INSTRUCTION = "请为以下对话生成摘要：\n";
    /** 压缩 marker synthetic 文本。 */
    public static final String COMPACTION_MARKER = "What did we do so far?";
    /** 自动压缩后的续跑提示（发给模型）。 */
    public static final String COMPACT_CONTINUE = "（上下文已压缩）Continue if you have next steps.";
    /** 超长 head 中段省略标记（头尾双保留，首部 Goal/Constraints 与尾部近况都是锚点）。 */
    public static final String OMITTED_MIDDLE_MARK = "…(中段过长已略)…";

    private SummaryPrompts() {
    }
}
