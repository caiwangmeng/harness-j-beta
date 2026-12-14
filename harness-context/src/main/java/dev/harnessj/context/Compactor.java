package dev.harnessj.context;

import dev.harnessj.common.ContextDefaults;
import dev.harnessj.common.prompts.ContextPrompts;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.Part;

import java.util.ArrayList;
import java.util.List;

/**
 * Context Compaction 阶梯降级（视图整形，OS 的 GC/OOM Killer）。[JC F-12][详细设计 §4.3 / §5.3]
 *
 * <p>铁律：
 * <ul>
 *   <li>纯函数返回新列表，绝不修改 Session 底层数据（视图压缩、全量存储）。</li>
 *   <li>System 消息神圣不可侵犯；绝不删/改 msg.toolCalls（保逻辑链防重复发起）。</li>
 *   <li>不能整条删除超长消息——否则模型看不到 ToolResult 会重复发起 → 死循环。</li>
 * </ul>
 * 水位与保护区都按 token 口径：水位 = usable×ratio（须低于摘要 threshold），保护区按最近 N 轮 user 轮对齐
 * （与 {@link SummaryCompactor} 同口径，不再是固定条数）。LLM 语义摘要（双轨中的贵轨）由引擎触发压缩任务时生成。
 */
public final class Compactor {

    private static final int TOOL_RESULT_MASK_THRESHOLD = ContextDefaults.DEF_TOOL_RESULT_MASK_THRESHOLD;
    private static final int PROTECT_TOOLCAP = ContextDefaults.DEF_PROTECT_TOOLCAP;
    private static final int HEAD = ContextDefaults.DEF_MASK_HEAD;
    private static final int TAIL = ContextDefaults.DEF_MASK_TAIL;

    public Compactor() {
    }

    public static Compactor defaults() {
        return new Compactor();
    }

    /**
     * 估算 token 量：**只计可被掩码的部分**（非 SYSTEM 消息）——Σ tokens(|text|) + Σ tokens(|toolName|+|arguments|)。
     * 水位必须与"能压的量"同源：system 神圣不可侵犯、永远不参与掩码，若把它算进水位，
     * 光靠大 system 段就会长期顶线、把历史往死里掩却永远降不下来（过度且无谓的信息损失）。ratio 为无余量密度。
     */
    static int estimateTokens(List<Message> msgs, double ratio) {
        long len = 0;
        for (Message m : msgs) {
            if (m.role() == Message.Role.SYSTEM) continue;
            len += m.text().length();
            for (Part p : m.parts()) {
                if (p instanceof Part.ToolCallPart tc) {
                    len += tc.name().length() + (tc.arguments() == null ? 0 : tc.arguments().length());
                }
            }
        }
        return TokenRatioEstimator.tokensOf(len, ratio);
    }

    /** 是否超水位线。watermarkTokens = usable×ratio（{@link ContextDefaults#DEF_VIEW_WATERMARK_RATIO}），含绝对下限。 */
    public boolean exceedsWaterline(List<Message> msgs, double ratio, int watermarkTokens) {
        return estimateTokens(msgs, ratio) > watermarkTokens;
    }

    /**
     * 发送前最终整形。超水位才动手，否则原样返回。
     *
     * @param ratio           无余量 chars→tokens 密度（动态采样）
     * @param watermarkTokens 触发水位（token）
     * @param protectTurns    保护区轮数（最近 N 个 user 轮不整段掩码）；&lt;=0 取内置默认语义至少保 1 轮
     */
    public List<Message> compact(List<Message> msgs, double ratio, int watermarkTokens, int protectTurns) {
        if (!exceedsWaterline(msgs, ratio, watermarkTokens)) return msgs;
        int n = msgs.size();
        int protectStart = protectStartByTurns(msgs, protectTurns);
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

    /** 保护区起点：倒数第 max(1,protectTurns) 个 user 轮起点。无 user 轮则全保护（不掩码）。 */
    static int protectStartByTurns(List<Message> all, int protectTurns) {
        int k = Math.max(1, protectTurns);
        int seen = 0;
        for (int i = all.size() - 1; i >= 0; i--) {
            Message m = all.get(i);
            if (m.role() == Message.Role.USER && !m.isObservation()) {
                seen++;
                if (seen == k) return i;
            }
        }
        return all.size();   // 轮数不足：全保护，本轮不掩码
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
