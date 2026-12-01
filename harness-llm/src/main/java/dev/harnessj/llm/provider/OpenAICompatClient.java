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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OpenAI 兼容流式 Provider（/chat/completions SSE）。适配智谱/DeepSeek/Qwen/OpenAI 等双协议端点。[JC F-03][OC provider 层经验]
 *
 * <p>细节全部对齐设计文档 §3.2：tool_calls arguments 分片拼完整才发 ToolCallReady；
 * assistant 带 tool_calls 时 content 显式空串；usage 取流尾 chunk（include_usage）；
 * 错误按状态码+文本分类，ContextOverflow 归一。
 */
public final class OpenAICompatClient implements LlmClient {

    private static final ObjectMapper M = new ObjectMapper();

    private final String baseUrl;
    private final String apiKey;
    private final HttpClient http;
    private final Map<String, String> extraHeaders;

    public OpenAICompatClient(String baseUrl, String apiKey) {
        this(baseUrl, apiKey, Map.of());
    }

    public OpenAICompatClient(String baseUrl, String apiKey, Map<String, String> extraHeaders) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.apiKey = apiKey;
        this.extraHeaders = extraHeaders;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(LlmDefaults.DEF_HTTP_CONNECT_TIMEOUT_SEC)).build();
    }

    private static Duration retryAfter(HttpResponse<?> resp) {
        return retryAfterOf(resp);
    }

    /**
     * 正文取非 synthetic Text parts；reasoning 不回放进 content（跨模型回放时同理丢弃）。[OC message-v2.ts:362]
     */
    private static String assistantText(Message m) {
        StringBuilder sb = new StringBuilder();
        for (Part p : m.parts()) {
            if (p instanceof Part.Text t && !t.synthetic()) sb.append(t.text());
        }
        return sb.toString();
    }

    private static String renderObservation(Message m) {
        String s = m.text();
        if (s.isEmpty()) {
            var st = m.parts().isEmpty() ? null : m.parts().get(0);
            s = st instanceof Part.ToolCallPart tc && tc.state() instanceof Part.ToolState.Failed f
                    ? LlmTexts.ERROR_PREFIX + f.error() : LlmTexts.EMPTY_OBSERVATION;
        }
        return s;
    }

    private static String mapFinish(String fr, boolean hasCalls) {
        if (hasCalls) return Message.FINISH_TOOL_CALLS;
        if (fr == null) return Message.FINISH_STOP;
        return switch (fr) {
            case "tool_calls", "function_call" -> Message.FINISH_TOOL_CALLS;
            default -> Message.FINISH_STOP;
        };
    }

    private static Duration retryAfterOf(HttpResponse<?> r) {
        java.util.OptionalLong v = r.headers().firstValueAsLong("retry-after");
        return v.isPresent() ? Duration.ofSeconds(v.getAsLong()) : null;
    }

    @Override
    public void stream(Ctx ctx, Request req, LlmEventHandler handler) throws LlmException {
        try {
            HttpResponse<java.io.InputStream> resp = send(ctx, req);
            int status = resp.statusCode();
            if (status < 200 || status >= 300) {
                String body = new String(resp.body().readAllBytes(), StandardCharsets.UTF_8);
                throw ErrorClassifier.classify(status, retryAfter(resp), body);
            }
            consume(ctx, resp.body(), handler);
        } catch (LlmException e) {
            throw e;
        } catch (java.net.http.HttpTimeoutException e) {
            throw new LlmException.ServerErrorException(LlmDefaults.DEF_PSEUDO_STATUS_TIMEOUT, "header timeout: " + e.getMessage());
        } catch (Exception e) {
            if (ctx.isCancelled()) throw new LlmException.AbortedError(ctx.cancelReason());
            String m = String.valueOf(e.getMessage());
            if (m.contains("connection reset") || m.contains("ECONNRESET"))
                throw new LlmException.ServerErrorException(LlmDefaults.DEF_PSEUDO_STATUS_RESET, "connection reset");
            throw new LlmException(m);
        }
    }

    private HttpResponse<java.io.InputStream> send(Ctx ctx, Request req) throws Exception {
        ObjectNode body = buildBody(req);
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + LlmDefaults.DEF_OPENAI_CHAT_COMPLETIONS))
                .timeout(Duration.ofMinutes(LlmDefaults.DEF_HTTP_REQUEST_TIMEOUT_MIN))
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .header("Authorization", "Bearer " + apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8));
        extraHeaders.forEach(b::header);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
    }

    ObjectNode buildBody(Request req) {
        ObjectNode body = M.createObjectNode();
        body.put("model", req.model());
        body.put("stream", true);
        ObjectNode sf = body.putObject("stream_options");
        sf.put("include_usage", true);
        body.put("max_tokens", req.maxOutputTokens());
        if (req.options() != null && req.options().temperature() != null) {
            body.put("temperature", req.options().temperature());
        }
        ArrayNode messages = body.putArray("messages");
        List<Message> normalized = HistoryFlattener.normalize(req.messages());
        ObjectNode sysNode = null;
        for (Message m : normalized) {
            if (m.role() == Message.Role.SYSTEM) {
                // system 已按静态段拆分发送（喂 Anthropic 断点）；此处并回单条，保持 OpenAI 侧载荷不变。
                if (sysNode == null) {
                    sysNode = messages.addObject().put("role", "system").put("content", m.text());
                } else {
                    sysNode.put("content", sysNode.path("content").asText() + m.text());
                }
            } else if (m.isObservation()) {
                messages.add(M.createObjectNode().put("role", "tool").put("tool_call_id", m.toolCallId())
                        .put("content", renderObservation(m)));
            } else if (m.role() == Message.Role.ASSISTANT) {
                ObjectNode an = messages.addObject();
                an.put("role", "assistant");
                String text = assistantText(m);
                an.put("content", text); // 带 tool_calls 也必须显式空串，否则兼容端点 400。[JC]
                var calls = m.toolCalls();
                if (!calls.isEmpty()) {
                    ArrayNode tca = an.putArray("tool_calls");
                    for (Part.ToolCallPart tc : calls) {
                        ObjectNode tn = tca.addObject();
                        tn.put("id", tc.callId()).put("type", "function");
                        tn.putObject("function").put("name", tc.name())
                                .put("arguments", tc.arguments() == null ? LlmTexts.EMPTY_ARGS : tc.arguments());
                    }
                }
            } else { // 普通 user（含 synthetic reminder/continue）
                messages.add(M.createObjectNode().put("role", "user").put("content", m.text()));
            }
        }
        if (req.tools() != null && !req.tools().isEmpty()) {
            ArrayNode ta = body.putArray("tools");
            for (ToolDefinition t : req.tools()) {
                ObjectNode fn = ta.addObject().put("type", "function").putObject("function");
                fn.put("name", t.name()).put("description", t.description());
                try {
                    fn.set("parameters", M.readTree(t.inputSchemaJson()));
                } catch (Exception e) {
                    fn.putObject("parameters");
                }
            }
        }
        return body;
    }

    /**
     * SSE 解析 → 统一 LlmEvent。工具分片按 index 归组，arguments 拼完整才发 ToolCallReady。
     */
    void consume(Ctx ctx, java.io.InputStream in, LlmEventHandler handler) throws Exception {
        Map<Integer, String[]> callAcc = new LinkedHashMap<>(); // idx -> [id,name,args]
        boolean textOpen = false;
        Message.Usage usage = null;
        String finishReason = null;
        boolean errored = false;
        StringBuilder errBody = new StringBuilder();

        try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (ctx.isCancelled()) {
                    in.close();
                    throw new LlmException.AbortedError(ctx.cancelReason());
                }
                if (line.startsWith("data:")) {
                    String data = line.substring(5).strip();
                    if (data.equals("[DONE]")) break;
                    JsonNode chunk;
                    try {
                        chunk = M.readTree(data);
                    } catch (Exception ignore) {
                        continue;
                    }
                    if (chunk.hasNonNull("error")) {
                        errored = true;
                        errBody.setLength(0);
                        errBody.append(chunk.get("error"));
                        continue;
                    }
                    JsonNode u = chunk.path("usage");
                    if (u.isObject() && u.has("prompt_tokens")) {
                        // OpenAI 语义：prompt_tokens 已含 cached_tokens。统一换算成
                        // 「未缓存输入 + 缓存读」两档，与 Anthropic 口径对齐，避免上层重复计数。
                        int prompt = u.path("prompt_tokens").asInt();
                        int cached = u.path("prompt_tokens_details").path("cached_tokens").asInt(0);
                        usage = new Message.Usage(Math.max(0, prompt - cached),
                                u.path("completion_tokens").asInt(),
                                u.path("completion_tokens_details").path("reasoning_tokens").asInt(0),
                                cached, 0);
                    }
                    JsonNode choice = chunk.path("choices").path(0);
                    if (choice.isMissingNode()) continue;
                    String fr = choice.path("finish_reason").asText(null);
                    if (fr != null && !"null".equals(fr)) finishReason = fr;
                    JsonNode delta = choice.path("delta");
                    String rc = delta.path("reasoning_content").asText(null);
                    if (rc != null && !rc.isEmpty()) {
                        if (!textOpen) {
                            handler.onEvent(new LlmEvent.ReasoningStart());
                        }
                        handler.onEvent(new LlmEvent.ReasoningDelta(rc));
                    }
                    String content = delta.path("content").asText(null);
                    if (content != null && !content.isEmpty()) {
                        if (!textOpen) {
                            handler.onEvent(new LlmEvent.TextStart());
                            textOpen = true;
                        }
                        handler.onEvent(new LlmEvent.TextDelta(content));
                    }
                    for (JsonNode tc : delta.path("tool_calls")) {
                        int idx = tc.path("index").asInt(0);
                        String[] acc = callAcc.computeIfAbsent(idx, k -> new String[]{"", "", ""});
                        if (tc.hasNonNull("id") && !tc.get("id").asText().isEmpty()) acc[0] = tc.get("id").asText();
                        JsonNode fn = tc.path("function");
                        if (fn.hasNonNull("name") && !fn.get("name").asText().isEmpty())
                            acc[1] = fn.get("name").asText();
                        if (fn.hasNonNull("arguments")) acc[2] += fn.get("arguments").asText();
                    }
                } else if (line.startsWith("event:error") || (line.startsWith(":") && line.contains("HTTP_STATUS/4"))) {
                    errored = true;
                }
            }
        }
        if (errored) throw ErrorClassifier.classify(0, null, errBody.toString());
        if (textOpen) handler.onEvent(new LlmEvent.TextEnd());
        for (String[] acc : callAcc.values()) {
            handler.onEvent(new LlmEvent.ToolCallReady(acc[0].isEmpty() ? LlmDefaults.DEF_CALL_ID_PREFIX_OPENAI + System.nanoTime() : acc[0], acc[1],
                    acc[2].isEmpty() ? LlmTexts.EMPTY_ARGS : acc[2]));
        }
        if (usage == null) usage = Message.Usage.ZERO;
        String reason = mapFinish(finishReason, !callAcc.isEmpty());
        if (!callAcc.isEmpty()) {
            handler.onEvent(new LlmEvent.StepFinish(usage));
        }
        handler.onEvent(new LlmEvent.Finish(reason, usage));
    }
}
