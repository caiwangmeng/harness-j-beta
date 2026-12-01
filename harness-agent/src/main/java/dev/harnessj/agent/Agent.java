package dev.harnessj.agent;

/**
 * Agent 定义。mode：primary(可派生)/subagent(被派生)/all。[JC F-09][OC agent/agent.ts]
 * AgentRunner 抽象打破 tools↔engine 包循环：task 工具依赖 AgentRunner，engine 实现它。[JC 约束]
 */
public record Agent(
        String name,
        Mode mode,
        String model,
        int maxTurns,           // 0 = 无硬上限（primary）；subagent 受限如 10
        boolean enableThinking,
        boolean planMode,
        String permissionProfile // yolo|default|plan|explore|strict
) {

    public static Agent primary(String model) {
        return new Agent("build", Mode.PRIMARY, model, 0, false, false, "default");
    }

    /**
     * 子智能体默认：只读沙箱、受限轮数、关闭慢思考求快。[JC F-09]
     */
    public static Agent subagent(String model) {
        return new Agent("explore", Mode.SUBAGENT, model, 10, false, false, "explore");
    }

    public enum Mode {PRIMARY, SUBAGENT, ALL}
}
