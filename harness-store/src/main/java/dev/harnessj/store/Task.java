package dev.harnessj.store;

/**
 * 引擎"任务队列"条目：Main Loop 每轮优先处理这些持久化任务，再走正常推理。
 * subtask / compaction 都是任务消息，崩溃后仍会执行。[OC prompt.ts:1144][详细设计 §2 步③]
 */
public sealed interface Task {

    /**
     * LLM 摘要压缩任务。overflow=true 表示由溢出兜底路径触发。
     */
    record Compaction(String taskId, boolean auto, boolean overflow) implements Task {
    }

    /**
     * 子智能体派生任务（task 工具写入，引擎派发给 SubagentRunner）。
     */
    record Subtask(String taskId, String prompt, String subagentType, String resumeTaskId) implements Task {
    }
}
