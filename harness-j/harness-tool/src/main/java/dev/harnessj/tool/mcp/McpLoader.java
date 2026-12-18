package dev.harnessj.tool.mcp;

import dev.harnessj.common.ToolDefaults;
import dev.harnessj.common.prompts.LlmTexts;
import dev.harnessj.schema.ToolDefinition;
import dev.harnessj.tool.BaseTool;
import dev.harnessj.tool.ToolOutput;
import dev.harnessj.tool.ToolRegistry;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * 把一个 MCP server 的工具适配进 Registry：命名 <sanitized_server>_<sanitized_tool>，输出走统一截断。[JC F-35][OC mcp/index.ts 精简]
 */
public final class McpLoader {

    private static final dev.harnessj.log.Log log = dev.harnessj.log.Logs.get(McpLoader.class);

    private static final String MCP_DESC_PREFIX = " 提供: ";
    private static final List<McpClient> CLIENTS = new ArrayList<>();

    private McpLoader() {
    }

    /**
     * 配置：{workDir}/.harness/mcp.json → {"servers":{"name":{"command":"npx","args":[...]}}}。无文件即空集，注册数返回。
     */
    public static synchronized int loadInto(ToolRegistry registry, Path workDir) {
        Path cfg = workDir.resolve(ToolDefaults.DEF_MCP_CONFIG_PATH);
        if (!Files.isRegularFile(cfg)) return 0;
        int count = 0;
        try {
            Iterator<Map.Entry<String, com.fasterxml.jackson.databind.JsonNode>> it =
                    ToolRegistry.mapper().readTree(Files.readString(cfg)).path("servers").fields();
            while (it.hasNext()) {
                var e = it.next();
                String server = e.getKey();
                String cmd = e.getValue().path("command").asText();
                List<String> args = new ArrayList<>();
                e.getValue().path("args").forEach(a -> args.add(a.asText()));
                if (cmd.isEmpty()) continue;
                try {
                    McpClient client = new McpClient(cmd, args);
                    CLIENTS.add(client);
                    for (McpClient.ToolInfo ti : client.listTools()) {
                        registry.register(new McpTool(
                                McpClient.sanitize(server) + "_" + McpClient.sanitize(ti.name()),
                                ti.name(), server + MCP_DESC_PREFIX + ti.description(), ti.inputSchemaJson(), client));
                        count++;
                    }
                } catch (Exception serverFail) {
                    log.warn("MCP server 接入失败（跳过）server={} err={}", server, serverFail.toString());
                }
            }
        } catch (IOException bad) {
            log.warn("MCP 配置解析失败（整段忽略）err={}", bad.toString());
        }
        return count;
    }

    public static synchronized void shutdown() {
        CLIENTS.forEach(McpClient::close);
        CLIENTS.clear();
    }

    static final class McpTool implements BaseTool {

        private final String harnessName;
        private final String mcpName;
        private final String description;
        private final String schemaJson;
        private final McpClient client;

        McpTool(String harnessName, String mcpName, String description, String schemaJson, McpClient client) {
            this.harnessName = harnessName;
            this.mcpName = mcpName;
            this.description = description;
            this.schemaJson = schemaJson;
            this.client = client;
        }

        @Override
        public String name() {
            return harnessName;
        }

        @Override
        public String permissionKey() {
            return "mcp";
        }

        @Override
        public ToolDefinition definition() {
            return new ToolDefinition(harnessName, description, schemaJson);
        }

        @Override
        public ToolOutput execute(Context ctx) throws Exception {
            String out = client.callTool(mcpName, ctx.args() == null ? LlmTexts.EMPTY_ARGS : ctx.args().toString());
            return out.startsWith(LlmTexts.ERROR_PREFIX) ? ToolOutput.error(out) : ToolOutput.ok(out);
        }
    }
}
