package dev.harnessj.context;

import dev.harnessj.common.ContextDefaults;
import dev.harnessj.common.prompts.ContextPrompts;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.Part;

import java.util.ArrayList;
import java.util.List;

/**
 * Context Compaction 阶梯降级（OS 的 GC/OOM Killer）。[JC F-12][详细设计 §4.3 / §5.3]
 *
 * <p>铁律：
 * <ul>
 *   <li>纯函数返回新列表，绝不修改 Session 底层数据（视图压缩、全量存储）。</li>
 *   <li>System 消息神圣不可侵犯；绝不删/改 msg.toolCalls（保逻辑链防重复发起）。</li>
 *   <li>不能整条删除超长消息——否则模型看不到 ToolResult 会重复发起 → 死循环。</li>
 * </ul>
 * LLM 语义摘要（双轨中的贵轨）由引擎触发压缩任务时生成；本类实现免费的机械剪枝轨。
 */
public final class Compactor {

    private static final int TOOL_RESULT_MASK_THRESHOLD = ContextDefaults.DEF_TOOL_RESULT_MASK_THRESHOLD;
    private static final int PROTECT_TOOLCAP = ContextDefaults.DEF_PROTECT_TOOLCAP;
    private static final int HEAD = ContextDefaults.DEF_MASK_HEAD;
    private static final int TAIL = ContextDefaults.DEF_MASK_TAIL;

    private final int maxChars;      // 水位线（生产按窗口换算）
    private final int retainLastMsgs; // 保护区条数

    public Compactor(int maxChars, int retainLastMsgs) {
        this.maxChars = maxChars;
        this.retainLastMsgs = retainLastMsgs;
    }

    public static Compactor defaults() {
        return new Compactor(ContextDefaults.DEF_COMPACT_WATERMARK_CHARS, ContextDefaults.DEF_COMPACT_RETAIN_LAST_MSGS);
    }

    /**
     * 估算长度 = Σ|content| + Σ(|toolName|+|arguments|)。[JC F-12]
     */
    static int estimateLength(List<Message> msgs) {
        long len = 0;
        for (Message m : msgs) {
            len += m.text().length();
            for (Part p : m.parts()) {
                if (p instanceof Part.ToolCallPart tc) {
                    len += tc.name().length() + (tc.arguments() == null ? 0 : tc.arguments().length());
                }
            }
        }
        return (int) len;
    }

    public boolean exceedsWaterline(List<Message> msgs) {
        return estimateLength(msgs) > maxChars;
    }

    /**
     * 发送前最终整形。[JC 算法]
     */
    public List<Message> compact(List<Message> msgs) {
        if (!exceedsWaterline(msgs)) return msgs;
        int n = msgs.size();
        int protectStart = Math.max(0, n - retainLastMsgs);
        List<Message> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            Message m = msgs.get(i);
            if (m.role() == Message.Role.SYSTEM) {
                out.add(m);
                continue;
            }
            boolean farHistory = i < protectStart;
            out.add(m.withParts(compactParts(m, farHistory)));
        }
        return out;
    }

    private List<Part> compactParts(Message m, boolean farHistory) {
        List<Part> ps = new ArrayList<>(m.parts());
        for (int i = 0; i < ps.size(); i++) {
            Part p = ps.get(i);
            if (p instanceof Part.ToolCallPart tc && tc.state() instanceof Part.ToolState.Completed comp) {
                String out = comp.output();
                if (out != null) {
                    if (farHistory && out.length() > TOOL_RESULT_MASK_THRESHOLD) {
                        out = String.format(ContextPrompts.TOOL_OUTPUT_MASKED, out.length());
                    } else if (out.length() > PROTECT_TOOLCAP) {
                        out = out.substring(0, HEAD) + ContextPrompts.HEAD_TAIL_MARK + out.substring(out.length() - TAIL);
                    }
                    if (!out.equals(comp.output())) {
                        ps.set(i, tc.withState(new Part.ToolState.Completed(comp.completedAt(), comp.compactedAt(), out)));
                    }
                }
            } else if (p instanceof Part.Reasoning r && farHistory && r.text().length() > ContextDefaults.DEF_REASONING_FOLD_THRESHOLD) {
                ps.set(i, new Part.Reasoning(ContextPrompts.REASONING_FOLDED, r.startMs(), r.endMs()));
            }
        }
        return ps;
    }
}
