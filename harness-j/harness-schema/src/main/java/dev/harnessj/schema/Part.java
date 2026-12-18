package dev.harnessj.schema;

import java.time.Instant;

/**
 * Message 的组成部分。part 是增量渲染、审计与压缩标记的挂载点。[OC schema/src/v1/session.ts]
 *
 * <p>核心设计：prune 采用"标记不删除"——{@code ToolState.Completed#compactedAt} /
 * {@code ToolState.Failed#compactedAt} 打时间戳，渲染模型请求时才替换为占位文本，
 * 底层全量数据永不修改（视图压缩、全量存储）。[JC F-12][OC compaction.ts:243-287]
 */
public sealed interface Part {

    /**
     * 便捷构造。
     */
    static Part.ToolCallPart pendingToolCall(String callId, String name) {
        return new Part.ToolCallPart(callId, name, null, new ToolState.Pending());
    }

    static Instant now() {
        return Instant.now();
    }

    /**
     * 工具执行状态机：PENDING → RUNNING → COMPLETED | FAILED。
     */
    sealed interface ToolState permits ToolState.Pending, ToolState.Running, ToolState.Completed, ToolState.Failed {

        default boolean terminal() {
            return this instanceof Completed || this instanceof Failed;
        }

        record Pending() implements ToolState {
        }

        record Running(long startedAt) implements ToolState {
        }

        /**
         * compactedAt 为 prune 的标记位（null = 未剪枝）。[OC compaction.ts:241-287]
         */
        record Completed(long completedAt, Long compactedAt, String output) implements ToolState {
        }

        /**
         * interrupted=true：被中断的 pending/running 工具合成回填，杜绝 tool_use 悬空。[OC message-v2.ts:349-360]
         * compactedAt 为 prune 标记位（null=未剪枝）：错误堆栈同样会撑爆上下文，与 Completed 同机制
         * "标记不删除"，渲染时 observation 替换为占位文本。
         */
        record Failed(long at, String error, boolean interrupted, Long compactedAt) implements ToolState {
            public Failed(long at, String error, boolean interrupted) {
                this(at, error, interrupted, null);
            }
        }
    }

    /**
     * 文本。synthetic=true 的（压缩续跑提示、reminder、subagent 注入）落库但渲染时可剔除。[OC]
     */
    record Text(String text, boolean synthetic) implements Part {
    }

    /**
     * 慢思考/推理输出。Phase1 的产物也以它落库，天然满足 ASSISTANT 合并约束。[JC F-02]
     */
    record Reasoning(String text, long startMs, long endMs) implements Part {
    }

    /**
     * 工具调用。arguments 在 ToolCallReady 之前为 null（参数未完整不解析不落库）。
     * [OC processor.ts:214-251]
     */
    record ToolCallPart(String callId, String name, String arguments, ToolState state) implements Part {
        public ToolCallPart withState(ToolState s) {
            return new ToolCallPart(callId, name, arguments, s);
        }
    }

    /**
     * 压缩任务消息（持久化排队，崩溃后仍会执行）。tailStartId=保留尾部起点消息 id。[OC compaction.ts:513-536]
     */
    record CompactionTask(boolean auto, boolean overflow, boolean completed, String tailStartId) implements Part {
        public CompactionTask(boolean auto, boolean overflow, boolean completed) {
            this(auto, overflow, completed, null);
        }
    }

    /**
     * step 结算：usage 三层汇总之 step 层 + 该轮快照 commit。[OC StepFinishPart][F-30/33]
     */
    record StepFinish(Message.Usage usage, String snapshotHash) implements Part {
    }
}
