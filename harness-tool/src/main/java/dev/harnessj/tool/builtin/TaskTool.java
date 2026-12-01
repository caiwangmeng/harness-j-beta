package dev.harnessj.tool.builtin;

import dev.harnessj.agent.Agent;
import dev.harnessj.agent.AgentRunner;
import dev.harnessj.schema.ToolDefinition;
import dev.harnessj.tool.BaseTool;
import dev.harnessj.tool.ToolOutput;

/**
 * spawn_subagent / task：注册为主 Registry 的普通工具（极简哲学，不引入 Chat Graph）。[JC F-09][OC tool/task.ts]
 * 子智能体全新上下文物理隔离、只读沙箱、受限轮数、结果浓缩回传。
 */
public final class TaskTool implements BaseTool {

    private volatile AgentRunner runner;

    public void bindRunner(AgentRunner runner) {
        this.runner = runner;
    }

    @Override
    public String name() {
        return "task";
    }

    @Override
    public String permissionKey() {
        return "task";
    }

    @Override
    public ToolDefinition definition() {
        String schema = """
                {"type":"object","properties":{
                  "description":{"type":"string","description":"3-5 词概述"},
                  "prompt":{"type":"string","description":"给子智能体的完整任务描述（它看不到当前上下文）"},
                  "subagent_type":{"type":"string","description":"explore(只读探路) 或 general"}},
                 "required":["description","prompt"]}""";
        return new ToolDefinition("task",
                "派生一个拥有独立上下文的子智能体处理探索类任务，返回浓缩报告。"
                        + " 适合大范围代码搜索/日志分析——避免主上下文膨胀。子智能体只读。", schema);
    }

    @Override
    public ToolOutput execute(Context ctx) throws Exception {
        if (runner == null) return ToolOutput.error("task 未绑定 runner");
        String prompt = ctx.str("prompt", null);
        if (prompt == null) return ToolOutput.error("缺少 prompt");
        String type = ctx.str("subagent_type", "explore");
        if (ctx.ask() != null && ctx.ask().ask("task", type) == BaseTool.AskGateway.Verdict.DENY) {
            return ToolOutput.error("task(" + type + ") 被权限策略拒绝");
        }
        Agent sub = "general".equals(type)
                ? new Agent("general", Agent.Mode.SUBAGENT, null, 10, false, false, "explore")
                : Agent.subagent(null);
        String report = runner.runSubagent(ctx.ctx(), sub, prompt, ctx.workDir(), ctx.sessionId());
        return ToolOutput.ok("subagent:" + type,
                "<task state=\"completed\"><task_result>\n" + report + "\n</task_result></task>");
    }
}
