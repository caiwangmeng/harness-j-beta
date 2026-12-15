package dev.harnessj.store;

/**
 * 引擎"任务队列"条目：Main Loop 每轮优先处理这些持久化任务，再走正常推理。
 * subtask / compaction 都是任务消息，崩溃后仍会执行。[OC prompt.ts:1144][详细设计 §2 步③]
 */
public sealed interface Task {

    /**
     * LLM 摘要压缩任务。overflow=true 表示由溢出兜底路径触发。
     *
     * @param reason 触发来源：{@code pre_check} 轮前预检 / {@code stream_finish} 流内 usage 触线 /
     *               {@code provider_413} provider 报溢出转压缩 / {@code manual} /compact /
     *               {@code restart} 重启后队列里的遗留任务。
     *               纯观测字段，落库格式 {@code c:auto:overflow:reason}（旧行缺省为 restart）。
     */
    record Compaction(String taskId, boolean auto, boolean overflow, String reason) implements Task {
        public Compaction(String taskId, boolean auto, boolean overflow) {
            this(taskId, auto, overflow, "restart");
        }
    }

    /**
     * 子智能体派生任务（task 工具写入，引擎派发给 SubagentRunner）。
     */
    record Subtask(String taskId, String prompt, String subagentType, String resumeTaskId) implements Task {
    }
}
