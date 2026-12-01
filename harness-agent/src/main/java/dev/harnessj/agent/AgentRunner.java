package dev.harnessj.agent;

import dev.harnessj.ctx.Ctx;

import java.nio.file.Path;

/**
 * 子智能体派生契约。task 工具依赖此抽象，engine 实现它——打破 tools↔engine 包循环。[JC F-09/约束]
 * 结果：子会话浓缩报告（最后一个 text part），主上下文只增一段摘要，物理隔离。
 */
public interface AgentRunner {

    /**
     * 运行一个子 agent，返回浓缩文本。
     *
     * @param parentSessionId 用于权限继承推导与级联取消
     */
    String runSubagent(Ctx ctx, Agent subagent, String taskPrompt, Path workDir, String parentSessionId);
}
