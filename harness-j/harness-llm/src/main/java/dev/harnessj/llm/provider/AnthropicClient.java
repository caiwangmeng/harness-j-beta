package dev.harnessj.llm.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.harnessj.common.LlmDefaults;
import dev.harnessj.common.prompts.LlmTexts;
import dev.harnessj.ctx.Ctx;
import dev.harnessj.llm.HistoryFlattener;
import dev.harnessj.llm.LlmClient;
import dev.harnessj.llm.LlmException;
import dev.harnessj.schema.LlmEvent;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.Part;
import dev.harnessj.schema.ToolDefinition;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Anthropic /v1/messages 流式 Provider。[JC F-03][OC claude 适配器差异表 §3.2]
 */
public final class AnthropicClient implements LlmClient {

    /**
     * Anthropic 单请求最多 4 个 cache_control 断点：3 个给 system 段，1 个留给 tools 末项。
     */
    private static final int SYSTEM_CACHE_POINTS = LlmDefaults.DEF_SYSTEM_CACHE_POINTS;
    private static final int MAX_CACHE_POINTS = LlmDefaults.DEF_MAX_CACHE_POINTS;

    private static final ObjectMapper M = new ObjectMapper();

    private final String baseUrl;
    private final String apiKey;
    private final HttpClient http;
    /**
     * 提示缓存开关：在 tools 末项与各 system 段尾打 cache_control。网关不认该字段时可关。
     */
    private final boolean promptCache;

    public AnthropicClient(String baseUrl, String apiKey) {
        this(baseUrl, apiKey, true);
    }

    public AnthropicClient(String baseUrl, String apiKey, boolean promptCache) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.apiKey = apiKey;
        this.promptCache = promptCache;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(LlmDefaults.DEF_HTTP_CONNECT_TIMEOUT_SEC)).build();
    }

    /**
     * usage 字段取值：后到事件（message_delta）带非零值即覆盖，缺失则保留先前值。
     */
    private static int nz(int cur, JsonNode usage, String field) {
        int v = usage.path(field).asInt(0);
        return v > 0 ? v : cur;
    }

    private static Duration retryAfterOf(HttpResponse<?> r) {
        java.util.OptionalLong v = r.headers().firstValueAsLong("retry-after");
        return v.isPresent() ? Duration.ofSeconds(v.getAsLong()) : null;
    }

    @Override
    public void stream(Ctx ctx, Request req, LlmEventHandler handler) throws LlmException {
        try {
            ObjectNode body = buildBody(req);

            HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(
                            (baseUrl.endsWith(LlmDefaults.DEF_ANTHROPIC_PATH) ? baseUrl : baseUrl + LlmDefaults.DEF_ANTHROPIC_PATH)
                                    + LlmDefaults.DEF_ANTHROPIC_MESSAGES))
                    .timeout(Duration.ofMinutes(LlmDefaults.DEF_HTTP_REQUEST_TIMEOUT_MIN))
                    .header("Content-Type", "application/json")
                    .header("x-api-key", apiKey)
                    .header("anthropic-version", LlmDefaults.DEF_ANTHROPIC_VERSION)
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8));
            HttpResponse<java.io.InputStream> resp = http.send(rb.build(), HttpResponse.BodyHandlers.ofInputStream());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw ErrorClassifier.classify(resp.statusCode(),
                        retryAfterOf(resp),
                        new String(resp.body().readAllBytes(), StandardCharsets.UTF_8));
            }
            parseSse(ctx, resp.body(), handler);
        } catch (LlmException e) {
            throw e;
        } catch (Exception e) {
            if (ctx.isCancelled()) throw new LlmException.AbortedError(ctx.cancelReason());
            throw new LlmException(String.valueOf(e.getMessage()));
        }
    }

    /**
     * 请求体构造。<b>包内可见而非 private</b>：配对硬约束（每个 tool_use 必须有对位 tool_result）
     * 只有在真正产出的 JSON 上断言才算数——flattener 修得再对，中间任何一道 role/空 content 转换
     * 把结果吞掉，线上照样 400。见 ToolPairingInRequestBodyTest；与 {@link OpenAICompatClient#buildBody} 同构。
     */
    ObjectNode buildBody(Request req) throws com.fasterxml.jackson.core.JsonProcessingException {
        ObjectNode body = M.createObjectNode();
        body.put("model", req.model());
        body.put("max_tokens", req.maxOutputTokens());
        body.put("stream", true);
        ArrayNode systemBlocks = M.createArrayNode();
        ArrayNode messages = body.putArray("messages");
        int cachePoints = 0;
        for (Message m : HistoryFlattener.normalize(req.messages())) {
            if (m.role() == Message.Role.SYSTEM) {
                // 每个静态段一个 block；段内自带 "\n\n" 分隔，故不再额外拼接。
                ObjectNode sb = systemBlocks.addObject();
                sb.put("type", "text").put("text", m.text());
                if (promptCache && cachePoints < SYSTEM_CACHE_POINTS) {
                    sb.putObject("cache_control").put("type", "ephemeral");
                    cachePoints++;
                }
            } else if (m.isObservation()) {
                ObjectNode tr = M.createObjectNode();
                tr.put("type", "tool_result").put("tool_use_id", m.toolCallId())
                        .put("content", m.text().isEmpty() ? LlmTexts.EMPTY_OBSERVATION : m.text());
                messages.addObject().put("role", "user").putArray("content").add(tr);
            } else if (m.role() == Message.Role.ASSISTANT) {
                ArrayNode blocks = messages.addObject().put("role", "assistant").putArray("content");
                for (Part p : m.parts()) {
                    if (p instanceof Part.Text t && !t.text().isBlank()) {
                        blocks.addObject().put("type", "text").put("text", t.text());
                    } else if (p instanceof Part.ToolCallPart tc) {
                        // arguments 为 null 也要<b>照发</b>：flattener 已按 callId 补好 tool_result，
                        // 这里跳过就造出"无对位 tool_use 的孤儿 tool_result"，同样 400。
                        // 与 OpenAICompatClient 的 EMPTY_ARGS 兜底同构；非 null 但非法 JSON 仍照原样抛出
                        // （由 stream() 转成 LlmException），不在此悄悄吞掉坏参数。
                        String rawArgs = tc.arguments() == null ? LlmTexts.EMPTY_ARGS : tc.arguments();
                        blocks.addObject().put("type", "tool_use").put("id", tc.callId()).put("name", tc.name())
                                .set("input", M.readTree(rawArgs));
                    }
                }
                if (blocks.isEmpty()) blocks.addObject().put("type", "text").put("text", LlmTexts.NO_CONTENT);
            } else {
                messages.addObject().put("role", "user").putArray("content").add(
                        M.createObjectNode().put("type", "text").put("text", m.text()));
            }
        }
        if (!systemBlocks.isEmpty()) body.set("system", systemBlocks);
        if (req.tools() != null && !req.tools().isEmpty()) {
            ArrayNode ta = body.putArray("tools");
            List<ToolDefinition> ts = req.tools();
            for (int i = 0; i < ts.size(); i++) {
                ToolDefinition t = ts.get(i);
                ObjectNode tn = ta.addObject();
                tn.put("name", t.name()).put("description", t.description());
                tn.set("input_schema", M.readTree(t.inputSchemaJson()));
                // tools 前缀最稳定（已按名排序），断点打在末项 → 整段 tools 进缓存。
                if (promptCache && i == ts.size() - 1 && cachePoints < MAX_CACHE_POINTS) {
                    tn.putObject("cache_control").put("type", "ephemeral");
                    cachePoints++;
                }
            }
        }
        return body;
    }

    /** 包级可见以便单测直接喂 SSE 文本断言收口分类（P0 的可测性前提）。 */
    void parseSse(Ctx ctx, java.io.InputStream in, LlmEventHandler handler) throws Exception {
        int[] inputTk = {0}, outputTk = {0}, cacheReadTk = {0}, cacheWriteTk = {0};
        String[] stop = {null};
        // 是否见到 message_stop：用于把 stop==null 再拆成「真掐流」与「网关不带 stop_reason 字段」
        // 两种（SE-4）。后者是方言差异，判成非终态会让每轮都白多跑一次；前者才可能真缺内容。
        boolean[] sawMessageStop = {false};
        int[] blockType = new int[32];   // 0 text 1 tool 2 thinking
        String[] blockId = new String[32];
        String[] blockName = new String[32];
        Map<Integer, StringBuilder> blockArgs = new java.util.HashMap<>();
        boolean textOpen = false, thinkOpen = false;

        try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (ctx.isCancelled()) {
                    in.close();
                    throw new LlmException.AbortedError(ctx.cancelReason());
                }
                if (!line.startsWith("data:")) continue;
                JsonNode d;
                try {
                    d = M.readTree(line.substring(5).strip());
                } catch (Exception ignore) {
                    continue;
                }
                String type = d.path("type").asText();
                switch (type) {
                    case "message_start" -> {
                        // 一律以模型回传的 usage 为准，不做任何本地估算。
                        JsonNode u = d.path("message").path("usage");
                        inputTk[0] = nz(inputTk[0], u, "input_tokens");
                        outputTk[0] = nz(outputTk[0], u, "output_tokens");
                        cacheWriteTk[0] = nz(cacheWriteTk[0], u, "cache_creation_input_tokens");
                        cacheReadTk[0] = nz(cacheReadTk[0], u, "cache_read_input_tokens");
                    }
                    case "content_block_start" -> {
                        int i = d.path("index").asInt(0);
                        JsonNode cb = d.path("content_block");
                        blockType[i] = switch (cb.path("type").asText()) {
                            case "tool_use" -> 1;
                            case "thinking" -> 2;
                            default -> 0;
                        };
                        blockId[i] = cb.path("id").asText("");
                        blockName[i] = cb.path("name").asText("");
                        if (blockType[i] == 0 && !textOpen) {
                            handler.onEvent(new LlmEvent.TextStart());
                            textOpen = true;
                        } else if (blockType[i] == 2 && !thinkOpen) {
                            handler.onEvent(new LlmEvent.ReasoningStart());
                            thinkOpen = true;
                        }
                    }
                    case "content_block_delta" -> {
                        int i = d.path("index").asInt(0);
                        JsonNode del = d.path("delta");
                        String dt = del.path("type").asText();
                        if (dt.equals("text_delta")) {
                            // thinking 块内也可能用 text_delta 承载内容，按块类型分流，防止思考泄漏成正文
                            if (blockType[i] == 2)
                                handler.onEvent(new LlmEvent.ReasoningDelta(del.path("text").asText("")));
                            else handler.onEvent(new LlmEvent.TextDelta(del.path("text").asText("")));
                        } else if (dt.equals("thinking_delta")) {
                            blockType[i] = 2;
                            handler.onEvent(new LlmEvent.ReasoningDelta(del.path("thinking").asText("")));
                        } else if (dt.equals("input_json_delta")) {
                            blockArgs.computeIfAbsent(i, k -> new StringBuilder()).append(del.path("partial_json").asText(""));
                            handler.onEvent(new LlmEvent.ToolInputDelta(blockId[i], del.path("partial_json").asText("")));
                        }
                    }
                    case "content_block_stop" -> {
                        int i = d.path("index").asInt(0);
                        if (blockType[i] == 1) {
                            StringBuilder acc = blockArgs.get(i);
                            String args = acc == null || acc.isEmpty() ? LlmTexts.EMPTY_ARGS : acc.toString();
                            handler.onEvent(new LlmEvent.ToolCallReady(blockId[i].isEmpty()
                                    ? LlmDefaults.DEF_CALL_ID_PREFIX_ANTHROPIC + System.nanoTime() : blockId[i], blockName[i], args));
                        } else if (blockType[i] == 0 && textOpen) {
                            handler.onEvent(new LlmEvent.TextEnd());
                            textOpen = false;
                        } else if (blockType[i] == 2 && thinkOpen) {
                            handler.onEvent(new LlmEvent.ReasoningEnd());
                            thinkOpen = false;
                        }
                    }
                    case "message_delta" -> {
                        stop[0] = d.path("delta").path("stop_reason").asText(null);
                        JsonNode u = d.path("usage");
                        outputTk[0] = nz(outputTk[0], u, "output_tokens");
                        inputTk[0] = nz(inputTk[0], u, "input_tokens");
                        cacheWriteTk[0] = nz(cacheWriteTk[0], u, "cache_creation_input_tokens");
                        cacheReadTk[0] = nz(cacheReadTk[0], u, "cache_read_input_tokens");
                    }
                    case "message_stop" -> sawMessageStop[0] = true;
                    case "error" -> throw ErrorClassifier.classify(0, null, d.path("error").toString());
                    default -> {
                    }
                }
            }
        }
        Message.Usage usage = new Message.Usage(inputTk[0], outputTk[0], 0, cacheReadTk[0], cacheWriteTk[0]);
        // 收口分类（P0-1A）。刻意不用 String.valueOf(stop[0]) —— 那会把 null 变成字符串 "null"
        // 落进 default，于是"流被掐断"与"网关回了我不认识的方言"两种情况同貌，正是本次排查
        // 查不到原因的直接来源（三者都记成 natural）。
        String reason;
        if (stop[0] == null && !sawMessageStop[0]) {
            // HTTP 200 但流没走完（掐流/半开连接）——真·不完整。不在此抛错重试：重试要复用同一个
            // handler，而引擎的 textBuf/newParts 跨尝试不重置，会把已吐的半句话拼两遍（SE-2）。
            reason = Message.FINISH_STREAM_TRUNCATED;
        } else if (stop[0] == null) {
            // 走到了 message_stop 却没有 stop_reason：网关方言差异，内容其实是完整的。
            // 判成非终态会让每轮白白多跑一次并烧一份钱（SE-4），这里按 stop 放行、由日志留痕。
            reason = Message.FINISH_STOP;
        } else {
            reason = switch (stop[0]) {
                case "tool_use" -> Message.FINISH_TOOL_CALLS;
                case "max_tokens" -> Message.FINISH_LENGTH;
                case "refusal" -> Message.FINISH_REFUSAL;
                // pause_turn=thinking 暂停（模型要我们原样发回继续）；end_turn/stop_sequence=真说完。
                // 未知方言降级为 stop 放行 —— 宁可漏判截断，不可因判据本身打断正常流量。
                case "end_turn", "stop_sequence", "pause_turn" -> Message.FINISH_STOP;
                default -> Message.FINISH_STOP;
            };
        }
        // 残参风险（SE-3）不在此处理：Anthropic 侧 ToolCallReady 只在 content_block_stop 才发，
        // 流中途断掉时参数根本不会成为可执行调用（且本类从不发 ToolInputStart，引擎的
        // argAcc 分支是惰性的）。该风险在 OpenAICompatClient —— 它无条件 flush callAcc。
        handler.onEvent(new LlmEvent.StepFinish(usage));
        handler.onEvent(new LlmEvent.Finish(reason, usage));
    }
}
