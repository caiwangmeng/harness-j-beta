package dev.harnessj.multiinput;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;

/**
 * 通义 Qwen ASR（OpenAI 兼容 /chat/completions + input_audio 部件）。
 *
 * <p>选它的原因：与 harness 现有的 LLM 通道同一套协议形态，纯 base64 内联音频，
 * <b>不需要公网可访问的文件 URL</b>（DashScope 的 paraformer 录音文件识别是异步任务制，
 * 要先把音频传到 OSS，不适合本地浏览器上传场景）。
 *
 * <p>注意：音频只在本次请求里出现，识别完立即丢弃，绝不进消息历史——否则每轮全额重放
 * 几百 KB base64，正是本工程最怕的上下文爆炸。[Harness详细设计 §4.3]
 */
public final class QwenAsr implements AsrEngine {

    private static final ObjectMapper M = new ObjectMapper();

    private final String baseUrl;   // 形如 https://host/compatible-mode/v1
    private final String apiKey;
    private final String model;
    /**
     * openai = /chat/completions + input_audio；dashscope = /services/aigc/multimodal-generation。
     */
    private final String style;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();

    public QwenAsr(String baseUrl, String apiKey, String model) {
        this(baseUrl, apiKey, model, "openai");
    }

    public QwenAsr(String baseUrl, String apiKey, String model, String style) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.apiKey = apiKey;
        this.model = model == null || model.isBlank() ? "qwen-audio-3.0-asr-flash" : model;
        this.style = style == null || style.isBlank() ? "openai" : style.trim().toLowerCase();
    }

    /**
     * 从主模型 base URL 推导 OpenAI 兼容端点（token-plan 网关两者同域）。
     */
    public static String deriveCompatibleBase(String from) {
        if (from == null || from.isBlank()) return "https://dashscope.aliyuncs.com/compatible-mode/v1";
        try {
            URI u = URI.create(from.trim());
            String scheme = u.getScheme() == null ? "https" : u.getScheme();
            return scheme + "://" + u.getHost()
                    + (u.getPort() > 0 && u.getPort() != 443 && u.getPort() != 80 ? ":" + u.getPort() : "")
                    + "/compatible-mode/v1";
        } catch (Exception bad) {
            return "https://dashscope.aliyuncs.com/compatible-mode/v1";
        }
    }

    /**
     * 包内可见，便于离线单测断言请求体结构。
     */
    static String buildBody(byte[] wav, String lang, String modelName) {
        ObjectNode root = M.createObjectNode();
        root.put("model", modelName);
        ArrayNode msgs = root.putArray("messages");
        ObjectNode um = msgs.addObject();
        um.put("role", "user");
        ArrayNode content = um.putArray("content");
        ObjectNode item = content.addObject();
        item.put("type", "input_audio");
        ObjectNode ia = item.putObject("input_audio");
        ia.put("data", "data:audio/wav;base64," + Base64.getEncoder().encodeToString(wav));
        ia.put("format", "wav");
        ObjectNode opt = root.putObject("asr_options");
        opt.put("language", lang == null || lang.isBlank() || "auto".equals(lang) ? "auto" : lang);
        opt.put("enable_itn", true);
        root.put("stream", false);
        return root.toString();
    }

    /**
     * DashScope 原生多模态形态：audio 直接吃 data URL。
     */
    static String buildDashBody(byte[] wav, String lang, String modelName) {
        ObjectNode root = M.createObjectNode();
        root.put("model", modelName);
        ArrayNode msgs = root.putObject("input").putArray("messages");
        ObjectNode um = msgs.addObject();
        um.put("role", "user");
        ArrayNode content = um.putArray("content");
        content.addObject().put("audio", "data:audio/wav;base64," + Base64.getEncoder().encodeToString(wav));
        ObjectNode sys = msgs.addObject();
        sys.put("role", "system");
        sys.putArray("content").addObject().put("text",
                "你是语音转写器。只输出听到的原文，不要解释、不要标点推测、不要翻译。");
        root.putObject("parameters").put("asr_options", lang == null || lang.isBlank() ? "auto" : lang);
        return root.toString();
    }

    static String extract(String json) throws AsrException {
        try {
            JsonNode root = M.readTree(json);
            JsonNode err = root.path("error");
            if (!err.isMissingNode()) throw new AsrException("ASR 返回错误: " + brief(err.toString()));
            JsonNode choice = root.path("choices").path(0);
            if (choice.isMissingNode()) choice = root.path("output").path("choices").path(0);
            JsonNode c = choice.path("message").path("content");
            String text;
            if (c.isArray()) {
                StringBuilder sb = new StringBuilder();
                for (JsonNode n : c) {
                    if (n.isTextual()) sb.append(n.asText());
                    else if (n.has("text")) sb.append(n.path("text").asText());
                }
                text = sb.toString();
            } else {
                text = c.asText("");
            }
            return text.trim();
        } catch (AsrException e) {
            throw e;
        } catch (Exception bad) {
            throw new AsrException("ASR 响应无法解析: " + brief(json));
        }
    }

    private static String brief(String s) {
        if (s == null) return "";
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= 300 ? t : t.substring(0, 300) + "…";
    }

    /**
     * dashscope 原生路径挂在 /api/v1 下，与 compatible-mode 不同根。
     */
    private String endpoint() {
        if (!"dashscope".equals(style)) return baseUrl + "/chat/completions";
        int i = baseUrl.indexOf("/compatible-mode");
        String root = i > 0 ? baseUrl.substring(0, i) : baseUrl;
        return root + "/api/v1/services/aigc/multimodal-generation/generation";
    }

    @Override
    public String name() {
        return "qwen-asr";
    }

    @Override
    public Status status() {
        if (apiKey == null || apiKey.isBlank()) {
            return Status.off(name(), "未配置 ASR API key（HARNESS_ASR_KEY 或 HARNESS_API_KEY）");
        }
        return Status.ok(name(), model);
    }

    @Override
    public String transcribe(byte[] audio, String mime, String lang) throws AsrException {
        if (audio == null || audio.length == 0) throw new AsrException("空音频");
        if (audio.length > Audio.MAX_BYTES) throw new AsrException("音频过大: " + audio.length + " 字节");
        byte[] wav = Audio.toWav16kMono(audio);
        double sec = Audio.seconds(wav);
        if (sec > 120) throw new AsrException("单段录音请控制在 120 秒内（当前约 " + (int) sec + " 秒）");
        String body = "dashscope".equals(style) ? buildDashBody(wav, lang, model) : buildBody(wav, lang, model);
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(endpoint()))
                    .timeout(Duration.ofSeconds(60))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (res.statusCode() / 100 != 2) {
                String b = brief(res.body());
                if (res.statusCode() == 400 && (b.isEmpty() || b.equals("{}"))) {
                    // 网关只回空体 400，通常意味着音频模型/音频载荷未开通
                    b = "网关拒收音频载荷（多为该 key 未开通音频模型；"
                            + "本域名的音频走 /api-ws/v1/realtime 而非 chat/completions）";
                }
                throw new AsrException("ASR " + res.statusCode() + ": " + b);
            }
            return extract(res.body());
        } catch (AsrException e) {
            throw e;
        } catch (Exception e) {
            throw new AsrException("ASR 调用失败: " + e.getMessage());
        }
    }
}
