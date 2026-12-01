package dev.harnessj.tool.builtin;

import dev.harnessj.common.ToolNames;
import dev.harnessj.common.prompts.ToolPrompts;
import dev.harnessj.schema.ToolDefinition;
import dev.harnessj.tool.BaseTool;
import dev.harnessj.tool.ToolOutput;
import dev.harnessj.tool.gateway.QuestionGateway;

import java.util.List;

/**
 * question 工具（F-32）：模型向人类提问的一等公民，与审批共用挂起-唤醒底座。[OC tool/question.ts]
 */
public final class QuestionTool implements BaseTool {

    private final QuestionGateway gateway;

    public QuestionTool(QuestionGateway gateway) {
        this.gateway = gateway;
    }

    @Override
    public String name() {
        return ToolNames.QUESTION;
    }

    @Override
    public ToolDefinition definition() {
        return new ToolDefinition(name(), ToolPrompts.QUESTION_DESCRIPTION, ToolPrompts.QUESTION_SCHEMA);
    }

    @Override
    public ToolOutput execute(Context ctx) throws Exception {
        if (gateway == null) return ToolOutput.error(ToolPrompts.QUESTION_NO_GATEWAY);
        String qs = ctx.args() != null && ctx.args().has("questions") ? ctx.args().get("questions").toString() : "[]";
        try {
            List<String> answers = gateway.ask(ctx.callId(), ctx.sessionId(), qs);
            StringBuilder sb = new StringBuilder(ToolPrompts.QUESTION_ANSWERED_HEADER);
            var qsNode = ctx.args().get("questions");
            for (int i = 0; i < qsNode.size(); i++) {
                sb.append(qsNode.get(i).path("question").asText()).append(" = ")
                        .append(i < answers.size() ? answers.get(i) : ToolPrompts.QUESTION_NO_ANSWER).append('\n');
            }
            return ToolOutput.ok(sb.toString().strip());
        } catch (InterruptedException e) {
            return ToolOutput.error(ToolPrompts.QUESTION_DENIED_OR_TIMEOUT);
        }
    }
}
