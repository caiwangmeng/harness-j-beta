package dev.harnessj.tool.builtin;

import dev.harnessj.common.ToolNames;
import dev.harnessj.common.prompts.ToolPrompts;
import dev.harnessj.schema.ToolDefinition;
import dev.harnessj.tool.BaseTool;
import dev.harnessj.tool.ToolOutput;
import dev.harnessj.tool.gateway.TodoSink;

/**
 * todowrite：结构化计划轨（P2 双轨之一）。全量替换语义，落 store + 回灌 JSON 全表。[OC todo.ts][F-31]
 */
public final class TodoTool implements BaseTool {

    private final TodoSink sink;

    public TodoTool(TodoSink sink) {
        this.sink = sink;
    }

    @Override
    public String name() {
        return ToolNames.TODOWRITE;
    }

    @Override
    public boolean readOnly() {
        return false;
    }

    @Override
    public ToolDefinition definition() {
        return new ToolDefinition(name(), ToolPrompts.TODO_DESCRIPTION, ToolPrompts.TODO_SCHEMA);
    }

    @Override
    public ToolOutput execute(Context ctx) throws Exception {
        if (sink == null) return ToolOutput.error(ToolPrompts.TODO_NO_SINK);
        String todosJson = ctx.args() != null && ctx.args().has("todos") ? ctx.args().get("todos").toString() : "[]";
        sink.save(ctx.sessionId(), todosJson);
        return ToolOutput.ok(todosJson);
    }
}
