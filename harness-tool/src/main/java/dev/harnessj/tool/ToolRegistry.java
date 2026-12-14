package dev.harnessj.tool;

import dev.harnessj.common.prompts.ToolPrompts;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.harnessj.ctx.Ctx;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.ToolDefinition;

import java.nio.file.Path;
import java.util.*;

/**
 * 动态注册表 + 分发路由 + 中间件链。[JC F-05][详细设计 §5.0]
 *
 * <p>统一流水：参数解码(失败→Invalid 文案) → middleware 链 → tool.execute → 异常转 isError，
 * 工具不存在/崩溃均不抛出，转 isError 结果交模型自纠错。
 */
public final class ToolRegistry {

    private static final dev.harnessj.log.Log log = dev.harnessj.log.Logs.get(ToolRegistry.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Map<String, BaseTool> tools = new LinkedHashMap<>();
    private final List<ToolMiddleware> middlewares = new ArrayList<>();
    private final Truncate truncate;

    public ToolRegistry(Truncate truncate) {
        this.truncate = truncate;
    }

    private static String sanitize(String name) {
        return name.replaceAll("[^A-Za-z0-9_-]", "_");
    }

    /**
     * 便捷：JSON 序列化工具结果元数据等。
     */
    public static ObjectMapper mapper() {
        return MAPPER;
    }

    public void register(BaseTool tool) {
        if (tools.containsKey(tool.name())) {
            log.warn("工具重名覆盖 name={}（后注册者赢，检查工具注册顺序）", tool.name());
        }
        tools.put(tool.name(), tool);
    }

    public void use(ToolMiddleware mw) {
        middlewares.add(mw);
    }

    public boolean contains(String name) {
        return tools.containsKey(name);
    }

    public boolean readOnly(String name) {
        BaseTool t = tools.get(name);
        return t != null && t.readOnly();
    }

    /**
     * 按名排序，保证 payload 稳定（利于 prompt cache 与 diff）。[JC F-05]
     */
    public List<ToolDefinition> getAvailableTools() {
        return tools.values().stream()
                .map(BaseTool::definition)
                .sorted(Comparator.comparing(ToolDefinition::name))
                .toList();
    }

    /**
     * 分发执行。返回的 isError 恒不抛异常。
     *
     * @param rawArguments 模型给出的原始 JSON
     */
    public ToolOutput execute(Ctx ctx, String sessionId, String callId, Path workDir,
                              String name, String rawArguments, List<Message> history,
                              BaseTool.AskGateway ask) {
        BaseTool tool = tools.get(name == null ? "" : name);
        if (tool == null) {
            return ToolOutput.error(String.format(ToolPrompts.REG_UNKNOWN_TOOL, name, String.join(", ", tools.keySet())));
        }
        JsonNode args;
        try {
            args = (rawArguments == null || rawArguments.isBlank()) ? MAPPER.createObjectNode()
                    : MAPPER.readTree(rawArguments);
        } catch (Exception bad) {
            // 参数校验失败是一等公民错误，文案自带"请重写"。[OC tool.ts:24-34]
            return ToolOutput.error(String.format(ToolPrompts.REG_BAD_ARGS, bad.getMessage()));
        }
        for (ToolMiddleware mw : middlewares) {
            Optional<ToolOutput> block = mw.before(name, args, workDir);
            if (block.isPresent()) return block.get();
        }
        try {
            ToolOutput out = tool.execute(new BaseTool.Context(ctx, sessionId, callId, workDir, args, history, ask));
            // 统一截断（工具不各自实现）；bash 自带 tail，用 metadata.skipTruncate 豁免。[JC F-27]
            if (truncate != null && !Boolean.TRUE.equals(out.metadata().get("skipTruncate"))) {
                Truncate.Result r = truncate.apply(sanitize(tool.name()), out.output(),
                        Boolean.TRUE.equals(out.metadata().get("tail")) ? Truncate.Direction.TAIL : Truncate.Direction.HEAD);
                if (r.truncated()) {
                    out = new ToolOutput(out.title(), r.text(), out.metadata(), out.attachments(), out.isError())
                            .withMeta("truncated", true).withMeta("outputPath", r.fullPath());
                }
            }
            return out;
        } catch (Throwable t) {
            // panic 兜底 → isError（等价 Go recover）。[JC §2.3]
            String msg = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
            return ToolOutput.error(String.format(ToolPrompts.REG_PANIC, msg));
        }
    }
}
