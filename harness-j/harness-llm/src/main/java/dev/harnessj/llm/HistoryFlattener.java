package dev.harnessj.llm;

import dev.harnessj.common.prompts.LlmTexts;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.Part;

import java.util.*;

/**
 * 发送历史规范化 —— ToolCall↔ToolResult 成对连续是 API 硬约束（截断/压缩/中断三路都不得产生孤儿）。[JC 约束3][OC message-v2.ts:147-360]
 *
 * <ol>
 *   <li>无内容且无工具调用的占位 assistant（崩溃残留）丢弃；</li>
 *   <li>非终态 tool part → 改写为 Failed(interrupted)；</li>
 *   <li><b>配对判据以「有无 tool 结果」为准，不以「state 是否终态」为准</b>：
 *       缺结果的 tool_use（含 Completed/Failed 终态缺行）一律合成回填，见 §F3；</li>
 *   <li>找不到对应 tool call 的孤儿 observation 剔除；重复结果只留首条；</li>
 *   <li>Completed/Failed 且打了 compactedAt 标记的工具输出渲染为占位文本（prune"标记不删除"的读取侧）。[OC message-v2.ts:293]</li>
 * </ol>
 *
 * <p><b>为什么结果的产出位置锚在 assistant 上</b：两个 Provider 都要求 tool 结果<b>紧跟其 assistant
 * 并与调用顺序对齐</b>（Anthropic 按 tool_use_id 对位但要求 user(tool_result) 紧随；OpenAI 兼容端
 * 直接校验 tool_calls 顺序）。而真实库里 observation 是逐条独立提交的，批次中途崩一次就会出现
 * 「c1 的真实结果排在 c2/c3 之后」——旧实现把合成结果统一 append 在 assistant 尾巴上，于是发出
 * [合成c2, 合成c3, 真实c1] 这种顺序，正好与声明的 [c1,c2,c3] 错位（已实测，见 HistoryFlattenerPairingTest）。
 * 现在统一在遍历到 assistant 时按声明顺序把<b>整批结果一次性吐完</b>，后续再遇到这些 callId 的
 * 真实 observation 就地跳过。副作用是天然抗乱序，代价是重排了本就该连续的消息 —— 属修正而非回归。
 *
 * <p><b>幂等</b>：本方法会被反复调用（{@code buildHistory} → 计量 → Provider 内部），
 * 因此第二次跑在第一次的结果上必须不再增删消息、不再改内容。为此合成结果的 id 由 callId 派生
 * 而非 {@code Ids.next()}——否则同一个 tool_result 在两次请求里 id 不同，落库审计与快照 diff 全部对不上。
 * （唯一每次变的是 {@code Failed.at} 时间戳，与旧实现一致，不影响配对与内容。）
 */
public final class HistoryFlattener {

    public static final String INTERRUPTED = LlmTexts.INTERRUPTED;
    public static final String PRUNED = LlmTexts.PRUNED;

    /** 合成 observation 的 id 前缀：真实 id 形如 {@code %013d-%06d}，不会与 {@code Ids.next()} 撞车。 */
    private static final String SYNTH_ID_PREFIX = "synth:";

    private HistoryFlattener() {
    }

    public static List<Message> normalize(List<Message> history) {
        // 先收齐全部 callId 再收结果：合成一遍时排在 assistant 之前的 observation（压缩残骸/历史导入）
        // 会因为 callIds 尚未登记而被当成孤儿<b>静默丢掉</b>。
        Set<String> callIds = new HashSet<>();
        Set<String> declaredByAssistant = new HashSet<>();  // 由 assistant 声明的 callId（结果锚点位）
        Set<String> pruned = new HashSet<>();
        for (Message m : history) {
            boolean assistant = m.role() == Message.Role.ASSISTANT;
            for (Part p : m.parts()) {
                if (p instanceof Part.ToolCallPart tc) {
                    callIds.add(tc.callId());
                    if (assistant) declaredByAssistant.add(tc.callId());
                    boolean compacted = (tc.state() instanceof Part.ToolState.Completed c && c.compactedAt() != null)
                            || (tc.state() instanceof Part.ToolState.Failed f && f.compactedAt() != null);
                    if (compacted) pruned.add(tc.callId());
                }
            }
        }
        // callId → 首个真实结果（重复结果只认首条，其余丢弃——同一 callId 多条 tool_result 同样 400）
        Map<String, Message> resultByCall = new HashMap<>();
        for (Message m : history) {
            if (m.isObservation() && callIds.contains(m.toolCallId())) {
                resultByCall.putIfAbsent(m.toolCallId(), m);
            }
        }

        List<Message> out = new ArrayList<>(history.size());
        Set<String> emitted = new HashSet<>();   // 已产出结果的 callId，防重复
        Set<String> declared = new HashSet<>();   // 已声明的 callId，跨消息去重
        for (Message m : history) {
            if (m.role() == Message.Role.ASSISTANT && m.toolCalls().isEmpty() && m.text().isBlank()
                    && m.parts().stream().noneMatch(p -> p instanceof Part.Reasoning)) {
                continue; // 空 assistant 占位丢弃
            }
            if (m.isObservation()) {
                if (!callIds.contains(m.toolCallId())) continue;          // 孤儿剔除
                // 结果一律锚在<b>它的 assistant</b> 处产出，且要排在其 tool_use 之后：
                // 就地发出会把结果落在 tool_use 前面（反向 400：tool_result without tool_use）。
                // 只有"没有任何 assistant 声明过它"的残骸才允许原地保留。
                if (declaredByAssistant.contains(m.toolCallId())) continue;
                if (!emitted.add(m.toolCallId())) continue;
                out.add(renderObservation(m, pruned.contains(m.toolCallId())));
                continue;
            }
            if (m.role() != Message.Role.ASSISTANT) {
                out.add(m);
                continue;
            }
            List<Part> parts = new ArrayList<>(m.parts().size());
            List<Part.ToolCallPart> batch = new ArrayList<>();
            for (Part p : m.parts()) {
                if (p instanceof Part.ToolCallPart tc) {
                    // 同一 callId 在两条 assistant 里重复声明（重放残留）：provider 会看到两个同 id
                    // 的 tool_use 却只有一个结果 → 只留首个。
                    if (!declared.add(tc.callId())) continue;
                    batch.add(tc);
                    parts.add(tc.state().terminal() ? tc
                            // 非终态 → 标成 interrupted，模型才看得出"这步没跑完"而不是假装成功
                            : tc.withState(new Part.ToolState.Failed(System.currentTimeMillis(), INTERRUPTED, true)));
                } else {
                    parts.add(p);
                }
            }
            out.add(m.withParts(List.copyOf(parts)));
            // 按声明顺序补齐整批结果：真实优先（内容原样），缺失则从 state 内联数据合成。
            for (Part.ToolCallPart tc : batch) {
                if (!emitted.add(tc.callId())) continue;
                Message real = resultByCall.get(tc.callId());
                out.add(real != null ? renderObservation(real, pruned.contains(tc.callId()))
                        : synthesize(tc, pruned.contains(tc.callId())));
            }
        }
        return out;
    }

    /** prune 读取侧：打了标记的结果渲染为占位文本，未打标记的原样发送。 */
    private static Message renderObservation(Message obs, boolean compacted) {
        return compacted ? Message.observation(obs.id(), obs.toolCallId(), PRUNED) : obs;
    }

    /**
     * 为缺失结果的 tool_use 造一条 tool_result。
     *
     * <p>内容优先级：prune 占位 &gt; state 内联的 output/error &gt; 中断占位。之所以能拿到真实内容，
     * 是因为 {@code Part.ToolState} 本就把结果内联在 part 上（"标记不删除"的另一半收益）——
     * 崩溃只丢了 observation <b>行</b>，没丢 observation <b>内容</b>。这比一律回填
     * {@code "[Tool execution was interrupted]"} 好得多：后者会让模型以为那步没做成而重做一遍。
     */
    private static Message synthesize(Part.ToolCallPart tc, boolean compacted) {
        String id = SYNTH_ID_PREFIX + tc.callId();
        if (compacted) return Message.observation(id, tc.callId(), PRUNED);
        if (tc.state() instanceof Part.ToolState.Completed c && notBlank(c.output())) {
            return Message.observation(id, tc.callId(), c.output());
        }
        if (tc.state() instanceof Part.ToolState.Failed f && notBlank(f.error())) {
            return Message.observation(id, tc.callId(), LlmTexts.ERROR_PREFIX + f.error());
        }
        return Message.observation(id, tc.callId(), LlmTexts.ERROR_PREFIX + INTERRUPTED);
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isEmpty();
    }

    /**
     * Completed 输出渲染：prune 标记 → 占位文本。Provider 拼 observation 内容时调用。
     */
    public static String renderToolOutput(Part.ToolState.Completed c) {
        return c.compactedAt() != null ? PRUNED : c.output();
    }
}
