package dev.harnessj.tool.builtin;

import dev.harnessj.schema.ToolDefinition;
import dev.harnessj.tool.BaseTool;
import dev.harnessj.tool.ToolOutput;
import dev.harnessj.tool.ToolRegistry;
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
        return "todowrite";
    }

    @Override
    public boolean readOnly() {
        return false;
    }

    @Override
    public ToolDefinition definition() {
        return new ToolDefinition("todowrite",
                "创建/更新当前会话的结构化待办清单（全量替换）。content/status(pending|in_progress|completed)/priority。",
                "{\"type\":\"object\",\"properties\":{\"todos\":{\"type\":\"array\",\"items\":{\"type\":\"object\","
                        + "\"properties\":{\"content\":{\"type\":\"string\"},\"status\":{\"type\":\"string\"},"
                        + "\"priority\":{\"type\":\"string\"}},\"required\":[\"content\"]}}},\"required\":[\"todos\"]}");
    }

    @Override
    public ToolOutput execute(Context ctx) throws Exception {
        if (sink == null) return ToolOutput.error("todo 存储未绑定");
        String todosJson = ctx.args() != null && ctx.args().has("todos") ? ctx.args().get("todos").toString() : "[]";
        sink.save(ctx.sessionId(), todosJson);
        return ToolOutput.ok(todosJson);
    }
}
