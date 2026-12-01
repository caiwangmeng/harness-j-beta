package dev.harnessj.common.prompts;

/**
 * 上下文压缩（Compactor 机械剪枝）注入给模型的占位文本。
 */
public final class ContextPrompts {

    /** 远期工具输出掩码：%d = 原始字节长度。 */
    public static final String TOOL_OUTPUT_MASKED = "...[早期工具输出已强制清理，原始长度: %d 字节]...";
    /** 保护区掐头去尾中段标记。 */
    public static final String HEAD_TAIL_MARK = "\n...[掐头去尾]...\n";
    /** 远期推理折叠。 */
    public static final String REASONING_FOLDED = "...[早期推理已折叠]...";

    private ContextPrompts() {
    }
}
