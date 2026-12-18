package dev.harnessj.tool;

import com.fasterxml.jackson.databind.JsonNode;
import dev.harnessj.ctx.Ctx;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.ToolDefinition;

import java.nio.file.Path;
import java.util.List;

/**
 * 工具契约。arguments 保持原始 JSON 延迟解析，Main Loop 对工具细节完全无知。[JC F-05/06][详细设计 §5.0]
 * description 里要"教导"模型正确使用；工具自带 JSON Schema。
 */
public interface BaseTool {

    String name();

    ToolDefinition definition();

    /**
     * 只读工具可并行；写类工具触发整批串行。[JC F-08]
     */
    default boolean readOnly() {
        return false;
    }

    /**
     * 权限名（默认同工具名）。bash/read/edit 等用于权限分类。
     */
    default String permissionKey() {
        return name();
    }

    ToolOutput execute(Context ctx) throws Exception;

    /**
     * 权限网关：由 engine 注入，返回三态决策。
     */
    interface AskGateway {
        /**
         * 资源级审批（如 bash 命令、edit 文件路径）；拒绝/挂起返回非 ALLOW。
         */
        Verdict ask(String tool, String resource);

        enum Verdict {ALLOW, DENY, BLOCKED}
    }

    /**
     * 执行环境。ask 把权限决策网关交回引擎（tool 层不依赖 permission 模块，保持分层单向）。
     */
    record Context(Ctx ctx, String sessionId, String callId, Path workDir,
                   JsonNode args, List<Message> history, AskGateway ask) {

        public String str(String field, String def) {
            return args != null && args.hasNonNull(field) ? args.get(field).asText() : def;
        }

        public int integer(String field, int def) {
            return args != null && args.hasNonNull(field) ? args.get(field).asInt(def) : def;
        }

        public boolean bool(String field, boolean def) {
            return args != null && args.hasNonNull(field) ? args.get(field).asBoolean(def) : def;
        }
    }
}
