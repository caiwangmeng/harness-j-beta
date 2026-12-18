package dev.harnessj.llm;

import dev.harnessj.common.prompts.LlmTexts;
import dev.harnessj.schema.Ids;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.Part;

import java.util.*;

/**
 * 发送历史规范化 —— ToolCall↔ToolResult 成对连续是 API 硬约束（截断/压缩/中断三路都不得产生孤儿）。[JC 约束3][OC message-v2.ts:147-360]
 *
 * <ol>
 *   <li>无内容且无工具调用的占位 assistant（崩溃残留）丢弃；</li>
 *   <li>非终态 tool part → 改写为 Failed(interrupted) 并合成 "[Tool execution was interrupted]" 观察结果；</li>
 *   <li>找不到对应 tool call 的孤儿 observation 剔除；</li>
 *   <li>Completed/Failed 且打了 compactedAt 标记的工具输出渲染为占位文本（prune"标记不删除"的读取侧）。[OC message-v2.ts:293]</li>
 * </ol>
 */
public final class HistoryFlattener {

    public static final String INTERRUPTED = LlmTexts.INTERRUPTED;
    public static final String PRUNED = LlmTexts.PRUNED;

    private HistoryFlattener() {
    }

    public static List<Message> normalize(List<Message> history) {
        Set<String> callIds = new HashSet<>();
        Map<String, Long> pruned = new java.util.HashMap<>();
        for (Message m : history) {
            for (Part p : m.parts()) {
                if (p instanceof Part.ToolCallPart tc) {
                    callIds.add(tc.callId());
                    if (tc.state() instanceof Part.ToolState.Completed c && c.compactedAt() != null) {
                        pruned.put(tc.callId(), c.compactedAt());
                    } else if (tc.state() instanceof Part.ToolState.Failed f && f.compactedAt() != null) {
                        pruned.put(tc.callId(), f.compactedAt());
                    }
                }
            }
        }
        List<Message> out = new ArrayList<>();
        for (Message m : history) {
            if (m.role() == Message.Role.ASSISTANT && m.toolCalls().isEmpty() && m.text().isBlank()
                    && m.parts().stream().noneMatch(p -> p instanceof Part.Reasoning)) {
                continue; // 空 assistant 占位丢弃
            }
            if (m.isObservation()) {
                if (!callIds.contains(m.toolCallId())) continue; // 孤儿剔除
                if (pruned.containsKey(m.toolCallId())) {        // prune 读取侧渲染
                    out.add(Message.observation(m.id(), m.toolCallId(), PRUNED));
                } else {
                    out.add(m);
                }
                continue;
            }
            List<Part> parts = new ArrayList<>();
            List<Message> synth = new ArrayList<>();
            for (Part p : m.parts()) {
                if (p instanceof Part.ToolCallPart tc && !(tc.state() instanceof Part.ToolState.Completed)) {
                    if (tc.state() instanceof Part.ToolState.Failed) {
                        parts.add(tc);
                    } else {
                        parts.add(tc.withState(new Part.ToolState.Failed(System.currentTimeMillis(), INTERRUPTED, true)));
                        synth.add(Message.observation(Ids.next(), tc.callId(), LlmTexts.ERROR_PREFIX + INTERRUPTED));
                    }
                } else {
                    parts.add(p);
                }
            }
            out.add(m.withParts(parts));
            out.addAll(synth);
        }
        return out;
    }

    /**
     * Completed 输出渲染：prune 标记 → 占位文本。Provider 拼 observation 内容时调用。
     */
    public static String renderToolOutput(Part.ToolState.Completed c) {
        return c.compactedAt() != null ? PRUNED : c.output();
    }
}
