package dev.harnessj.tool.mcp;

import dev.harnessj.common.ToolDefaults;
import dev.harnessj.common.prompts.LlmTexts;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * MCP Lite：stdio JSON-RPC 客户端。[JC F-35][OC mcp/index.ts 精简]
 * 支持 initialize → tools/list → tools/call；工具名净化为 harness 合法标识。
 */
public final class McpClient implements AutoCloseable {

    private static final ObjectMapper M = new ObjectMapper();

    private final Process proc;
    private final OutputStream out;
    private final BufferedReader in;
    private final AtomicInteger id = new AtomicInteger(1);

    public McpClient(String command, List<String> args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(command);
        cmd.addAll(args);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(false);
        proc = pb.start();
        out = proc.getOutputStream();
        in = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
        ObjectNode params = M.createObjectNode();
        params.put("protocolVersion", ToolDefaults.DEF_MCP_PROTOCOL_VERSION);
        params.set("capabilities", M.createObjectNode());
        params.set("clientInfo", M.createObjectNode().put("name", ToolDefaults.DEF_MCP_CLIENT_NAME).put("version", ToolDefaults.DEF_MCP_CLIENT_VERSION));
        rpc("initialize", params);
        notify("notifications/initialized", M.createObjectNode());
    }

    /**
     * 非 [A-Za-z0-9_-] → _。[OC catalog.ts:117]
     */
    public static String sanitize(String s) {
        return s.replaceAll("[^A-Za-z0-9_-]", "_");
    }

    public List<ToolInfo> listTools() throws Exception {
        JsonNode r = rpc("tools/list", M.createObjectNode());
        List<ToolInfo> out = new ArrayList<>();
        for (JsonNode t : r.path("tools")) {
            out.add(new ToolInfo(t.path("name").asText(), t.path("description").asText(""),
                    t.path("inputSchema").toString()));
        }
        return out;
    }

    /**
     * 返回拼接的文本内容；isError 时以 ERROR 前缀。
     */
    public String callTool(String name, String argsJson) throws Exception {
        JsonNode r = rpc("tools/call", M.createObjectNode().put("name", name)
                .set("arguments", argsJson == null || argsJson.isBlank() ? M.createObjectNode() : M.readTree(argsJson)));
        StringBuilder sb = new StringBuilder();
        for (JsonNode c : r.path("content")) {
            if ("text".equals(c.path("type").asText())) sb.append(c.path("text").asText());
            else if ("image".equals(c.path("type").asText())) sb.append(LlmTexts.IMAGE_OMITTED);
        }
        if (r.path("isError").asBoolean(false)) return LlmTexts.ERROR_PREFIX + " " + sb;
        return sb.isEmpty() ? LlmTexts.MCP_NO_TEXT : sb.toString();
    }

    private JsonNode rpc(String method, JsonNode params) throws Exception {
        int rid = id.getAndIncrement();
        ObjectNode req = M.createObjectNode().put("jsonrpc", "2.0").put("id", rid).put("method", method)
                .set("params", params);
        send(req);
        String line;
        while ((line = in.readLine()) != null) {
            if (line.isBlank()) continue;
            JsonNode n = M.readTree(line);
            if (n.has("id") && n.get("id").asInt() == rid) {
                if (n.has("error")) throw new IllegalStateException(LlmTexts.MCP_ERROR_PREFIX + n.get("error"));
                return n.path("result");
            }
        }
        throw new IllegalStateException(LlmTexts.MCP_STREAM_END);
    }

    private void notify(String method, JsonNode params) throws Exception {
        send(M.createObjectNode().put("jsonrpc", "2.0").put("method", method).set("params", params));
    }

    private synchronized void send(JsonNode node) throws Exception {
        out.write((node.toString() + "\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    @Override
    public void close() {
        try {
            proc.descendants().forEach(ProcessHandle::destroyForcibly);
            proc.destroy();
            if (!proc.waitFor(ToolDefaults.DEF_MCP_CLOSE_GRACE_SEC, java.util.concurrent.TimeUnit.SECONDS)) proc.destroyForcibly();
        } catch (Exception ignore) {
        }
    }

    public record ToolInfo(String name, String description, String inputSchemaJson) {
    }
}
