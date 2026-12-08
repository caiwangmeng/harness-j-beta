package dev.harnessj.context;

import dev.harnessj.schema.Message;
import dev.harnessj.schema.Part;
import dev.harnessj.schema.ToolDefinition;

import java.util.List;

/**
 * Body 文本计量：只数真正写进请求 body 的文本字符 —— 各 system 段、tools schema、
 * Text part、{@code ToolCallPart.arguments}；不含 JSON 结构字符、不含 reasoning
 * （推理不回放给模型）。{@link TokenRatioEstimator} 的采样分母与溢出增量判定共用此口径，
 * 保证 ratio 的分子分母来自同一份文本。
 *
 * <p><b>入参必须是 {@code HistoryFlattener.normalize} 之后的视图</b>（与 Provider 序列化前的
 * 最终列表一致）：prune 命中的 observation 在 body 里是占位符而非全文，按未规范化的历史计量
 * 会让分母系统性虚大，把 ratio 压向钳制下限 → 增量漏判（危险方向）。
 */
public final class PromptSizer {

    private PromptSizer() {
    }

    /** 三段体积（字符）：system / tools schema / history（含 observation）。 */
    public record Budget(int system, int tools, int history) {
        public int total() {
            return system + tools + history;
        }
    }

    public static Budget measure(List<Message> msgs, List<ToolDefinition> tools) {
        int sys = 0, hist = 0;
        for (Message m : msgs) {
            if (m.role() == Message.Role.SYSTEM) sys += messageChars(m);
            else hist += messageChars(m);
        }
        return new Budget(sys, toolsChars(tools), hist);
    }

    /** 单条消息按 Provider 回放后的 body 文本字符数（Anthropic/OpenAI 两口径此值一致）。 */
    public static int messageChars(Message m) {
        if (m.role() != Message.Role.ASSISTANT) return m.text().length();
        int chars = 0;
        for (Part p : m.parts()) {
            if (p instanceof Part.Text t && !t.synthetic()) chars += t.text().length();
            else if (p instanceof Part.ToolCallPart tc) {
                chars += tc.name().length() + (tc.arguments() == null ? 0 : tc.arguments().length());
            }
        }
        return chars;
    }

    public static int toolsChars(List<ToolDefinition> tools) {
        if (tools == null) return 0;
        int chars = 0;
        for (ToolDefinition d : tools) {
            chars += d.name().length() + (d.description() == null ? 0 : d.description().length())
                    + (d.inputSchemaJson() == null ? 0 : d.inputSchemaJson().length());
        }
        return chars;
    }

    /**
     * 增量字符数：自锚点（上一轮带回真实 usage 的 assistant）以来 body 真正新增的文本 ——
     * 锚点自身的渲染内容（其文本/tool_use 产生于被度量那次请求之后）+ 其后所有非 system 消息
     * （工具输出/用户插话）。system 段 id 每轮新生成、字典序恒在锚点后，必须剔除；
     * 剪枝/掩码让旧消息变小的部分不回抵（宁可高估，提早压缩不误判安全）。
     */
    public static long deltaSince(List<Message> history, Message anchor) {
        if (anchor == null) return 0;
        long chars = 0;
        for (Message m : history) {
            if (m.role() == Message.Role.SYSTEM) continue;
            if (m.id().compareTo(anchor.id()) >= 0) chars += messageChars(m);
        }
        return chars;
    }
}
