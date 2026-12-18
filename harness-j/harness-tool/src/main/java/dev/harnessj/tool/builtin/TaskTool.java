package dev.harnessj.tool.builtin;

import dev.harnessj.common.EngineDefaults;
import dev.harnessj.common.ToolDefaults;
import dev.harnessj.common.ToolNames;
import dev.harnessj.common.prompts.ToolPrompts;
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
        return ToolNames.TASK;
    }

    @Override
    public String permissionKey() {
        return ToolNames.TASK;
    }

    @Override
    public ToolDefinition definition() {
        return new ToolDefinition(name(), ToolPrompts.TASK_DESCRIPTION, ToolPrompts.TASK_SCHEMA);
    }

    @Override
    public ToolOutput execute(Context ctx) throws Exception {
        if (runner == null) return ToolOutput.error(ToolPrompts.TASK_NO_RUNNER);
        String prompt = ctx.str("prompt", null);
        if (prompt == null) return ToolOutput.error(ToolPrompts.TASK_MISSING_PROMPT);
        String type = ctx.str("subagent_type", ToolDefaults.DEF_TASK_TYPE_DEFAULT);
        if (ctx.ask() != null && ctx.ask().ask(ToolNames.TASK, type) == BaseTool.AskGateway.Verdict.DENY) {
            return ToolOutput.error(ToolPrompts.TASK_DENIED_PREFIX + type + ToolPrompts.TASK_DENIED_SUFFIX);
        }
        Agent sub = "general".equals(type)
                ? new Agent("general", Agent.Mode.SUBAGENT, null, EngineDefaults.DEF_SUBAGENT_MAX_TURNS, false, false, ToolDefaults.DEF_TASK_PROFILE)
                : Agent.subagent(null);
        String report = runner.runSubagent(ctx.ctx(), sub, prompt, ctx.workDir(), ctx.sessionId());
        return ToolOutput.ok("subagent:" + type,
                String.format(ToolPrompts.TASK_REPORT_WRAP, report));
    }
}
