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
            int missing = 0;
            for (int i = 0; i < qsNode.size(); i++) {
                String a = i < answers.size() ? answers.get(i) : null;
                // 空串也要显式标出来：等待已收齐才唤醒，出现空值只可能是超时兜底或用户主动跳过，
                // 模型必须知道这一题没答案，不能拿空字符串当"用户同意了"继续往下做。
                boolean blank = a == null || a.isBlank();
                if (blank) missing++;
                sb.append(qsNode.get(i).path("question").asText()).append(" = ")
                        .append(blank ? ToolPrompts.QUESTION_NO_ANSWER : a).append('\n');
            }
            if (missing > 0 && missing < qsNode.size()) {
                sb.append(ToolPrompts.QUESTION_PARTIAL_NOTE.formatted(missing, qsNode.size()));
            }
            return ToolOutput.ok(sb.toString().strip());
        } catch (InterruptedException e) {
            return ToolOutput.error(ToolPrompts.QUESTION_DENIED_OR_TIMEOUT);
        }
    }
}
