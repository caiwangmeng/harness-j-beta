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
     * 文本来源。<b>与 {@code synthetic} 正交</b>：origin 答"这段是谁写的"，synthetic 答"渲染时可不可剔除"。
     *
     * <p>两者历史上被混用（{@code Message.text()} 只认 synthetic），导致"引擎写过这句话"这一知识
     * 在落库那一刻就被丢弃 —— 模型随后把它当工具输出复述，并在下一轮自我坐实为"检测到注入"。
     * 详见 引擎注入治理-评审与定级-20261219.md。
     *
     * <p>用 {@code null} 表示"未标注"而非默认 {@code HUMAN}：旧库行与既有构造点保持原语义（零行为漂移），
     * 而 {@code ENGINE}/{@code TOOL} 只由引擎显式打上，判据侧一律按"未标注＝非 ENGINE"处理，
     * 不会把工具输出静默误标成真人输入。
     */
    enum Origin {
        /** 真人输入。 */
        HUMAN,
        /** 工具返回的不可信数据。 */
        TOOL,
        /** 引擎自己写的祈使句（recovery 尾注 / doom-loop 提醒 / 压缩续跑提示）。 */
        ENGINE,
        /** 子智能体报告。 */
        SUBAGENT
    }

    /**
     * 文本。
     *
     * <p>{@code synthetic=true}：落库但不进请求体（当前只有压缩 marker 一类真用它）。
     * <p>{@code origin=ENGINE}：进请求体，但**必须**与工具原文分列成独立 part，
     *     这样渲染层能只剔除/隔离引擎文案，而不动工具输出的一个字节。
     *
     * <p>2 参构造保留为"未标注"（origin=null），因此全工程既有 25 处构造点无需改动。
     */
    record Text(String text, boolean synthetic, Origin origin) implements Part {

        /** 既有调用点与旧库行的缺省：不标注来源，语义与加分量前逐字节等价。 */
        public Text(String text, boolean synthetic) {
            this(text, synthetic, null);
        }

        /** 引擎注入专用：仍然发给模型（synthetic=false），但身份可判别。 */
        public static Text engine(String text) {
            return new Text(text, false, Origin.ENGINE);
        }

        /** 是否由引擎写入（未标注视为非引擎，保持旧行为）。 */
        public boolean fromEngine() {
            return origin == Origin.ENGINE;
        }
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
