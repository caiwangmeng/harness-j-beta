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
 *
 * <p><b>掩码对象是 observation USER 消息的文本</b>——工具输出进 body 的唯一载体（两个 Provider 都渲染
 * observation 的 {@code m.text()}，assistant 侧 {@code ToolState.Completed.output} 根本不回放）。
 * 掩 assistant 的 state.output 副本对真实 prompt 零作用，是已修复的 P0 缺陷，勿再改回。
 *
 * <p><b>入参必须是 {@code HistoryFlattener.normalize} 之后的视图</b>（与 {@link PromptSizer} 同契约）：
 * 已 prune 的 observation 在 body 里是占位符，按未规范化全文计水位会系统性虚高、每轮空转掩码。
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
     * observation 全文计入 text()，与掩码目标（observation 文本）同口径。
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
     * 发送前最终整形。超水位才动手，否则原样返回。入参须为规范化视图（见类注释）。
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
            out.add(m.isObservation() ? maskObservation(m, farHistory) : m);
        }
        return out;
    }

    /** 保护区起点：倒数第 max(1,protectTurns) 个 user 轮起点。无 user 轮则全保护（不掩码）。 */
    static int protectStartByTurns(List<Message> all, int protectTurns) {
        int k = Math.max(1, protectTurns);
        int seen = 0;
        for (int i = all.size() - 1; i >= 0; i--) {
            Message m = all.get(i);
            if (m.isHumanTurn()) {   // 引擎注入不占轮次名额（见 Message.isHumanTurn）
                seen++;
                if (seen == k) return i;
            }
        }
        return all.size();   // 轮数不足：全保护，本轮不掩码
    }

    /**
     * 掩码 observation 消息文本（工具输出进 body 的唯一副本）：远期超阈值整段掩码（保留原始长度），
     * 保护区超 cap 掐头去尾。只替换 Text 内容、不删消息，tool_call↔observation 配对不变。
     * 已 prune 的 observation 在规范化视图里已是短占位符，天然不会被二次处理。
     */
    private static Message maskObservation(Message m, boolean farHistory) {
        List<Part> ps = new ArrayList<>(m.parts());
        boolean changed = false;
        for (int i = 0; i < ps.size(); i++) {
            if (ps.get(i) instanceof Part.Text t && !t.synthetic()) {
                String masked = maskText(t.text(), farHistory);
                if (!masked.equals(t.text())) {
                    // 必须带上原 origin：掩码只改内容不改来源，否则 TOOL part 会被静默降级成"未标注"
                    ps.set(i, new Part.Text(masked, false, t.origin()));
                    changed = true;
                }
            }
        }
        return changed ? m.withParts(ps) : m;
    }

    private static String maskText(String out, boolean farHistory) {
        if (farHistory && out.length() > TOOL_RESULT_MASK_THRESHOLD) {
            return String.format(ContextPrompts.TOOL_OUTPUT_MASKED, out.length());
        }
        if (out.length() > PROTECT_TOOLCAP) {
            return out.substring(0, HEAD) + ContextPrompts.HEAD_TAIL_MARK + out.substring(out.length() - TAIL);
        }
        return out;
    }
}
