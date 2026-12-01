package dev.harnessj.tool.builtin;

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
        return "question";
    }

    @Override
    public ToolDefinition definition() {
        return new ToolDefinition("question",
                "向人类提出澄清问题并等待回答。questions: [{question, header(≤30字符), options:[{label,description}], multiple}]",
                "{\"type\":\"object\",\"properties\":{\"questions\":{\"type\":\"array\",\"items\":{\"type\":\"object\","
                        + "\"properties\":{\"question\":{\"type\":\"string\"},\"header\":{\"type\":\"string\"},"
                        + "\"options\":{\"type\":\"array\",\"items\":{\"type\":\"object\",\"properties\":"
                        + "{\"label\":{\"type\":\"string\"},\"description\":{\"type\":\"string\"}}}},\"multiple\":{\"type\":\"boolean\"}},"
                        + "\"required\":[\"question\"]}}},\"required\":[\"questions\"]}");
    }

    @Override
    public ToolOutput execute(Context ctx) throws Exception {
        if (gateway == null) return ToolOutput.error("question 网关未绑定（交互入口才启用）");
        String qs = ctx.args() != null && ctx.args().has("questions") ? ctx.args().get("questions").toString() : "[]";
        try {
            List<String> answers = gateway.ask(ctx.callId(), ctx.sessionId(), qs);
            StringBuilder sb = new StringBuilder("User has answered:\n");
            var qsNode = ctx.args().get("questions");
            for (int i = 0; i < qsNode.size(); i++) {
                sb.append(qsNode.get(i).path("question").asText()).append(" = ")
                        .append(i < answers.size() ? answers.get(i) : "(无回答)").append('\n');
            }
            return ToolOutput.ok(sb.toString().strip());
        } catch (InterruptedException e) {
            return ToolOutput.error("提问被拒绝或超时，请基于已有信息决策或优雅收尾");
        }
    }
}
