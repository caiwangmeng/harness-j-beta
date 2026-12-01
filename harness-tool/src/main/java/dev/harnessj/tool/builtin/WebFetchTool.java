package dev.harnessj.tool.builtin;

import dev.harnessj.schema.ToolDefinition;
import dev.harnessj.tool.BaseTool;
import dev.harnessj.tool.ToolOutput;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * web_fetch：把「抓网页」从 bash+curl+sed 里拿回来。
 *
 * <p>动机（真实会话 web-1796006182636 的教训）：模型用 curl 探网时，
 * ① 域名不可达被 {@code curl -sL} 静默吞掉 → harness 判成功、模型白换 4 轮域名；
 * ② {@code sed 's/<[^>]*>//g'} 去不掉跨行标签与 {@code <script>} 正文 → 3KB 的 GA 埋点 JS 当成文档进了上下文。
 *
 * <p>本工具保证：状态码显式回传（非 2xx 一律 isError）、script/style/comment 真删掉、
 * 截断带续读提示、同 host 结论走 {@link NetReachability} 缓存避免重复试探。
 */
public final class WebFetchTool implements BaseTool {

    /**
     * 单次下载上限（防大文件把内存吃光）。
     */
    private static final int MAX_DOWNLOAD_BYTES = 8 * 1024 * 1024;
    private static final int DEFAULT_MAX_CHARS = 8_000;
    private static final int DEFAULT_TIMEOUT_MS = 15_000;
    // ---- HTML → 纯文本 ----
    private static final Pattern DROP = Pattern.compile(
            "(?is)<(script|style|noscript|template|svg|iframe)\\b.*?</\\1>|<!--.*?-->");
    private static final Pattern BLOCK_END = Pattern.compile(
            "(?i)</(p|div|section|article|li|tr|h[1-6]|td|th|blockquote|pre|ul|ol|table|br)\\s*>|<br\\s*/?>");
    private static final Pattern TAG = Pattern.compile("(?s)<[^>]+>");
    private static final Pattern BLANKS = Pattern.compile("\\n{3,}");
    private static final Pattern SPACES = Pattern.compile("[ \\t\\u00a0]{2,}");
    private final HttpClient http = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private static byte[] readCapped(InputStream in, int max) throws Exception {
        try (in) {
            byte[] buf = new byte[8192];
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
                if (bos.size() >= max) break;
            }
            return bos.toByteArray();
        }
    }

    private static String contentType(HttpResponse<?> r) {
        return r.headers().firstValue("content-type").orElse("unknown");
    }

    private static String decode(byte[] raw, HttpResponse<?> r) {
        String cs = contentType(r);
        Matcher m = Pattern.compile("charset=([\\w\\-]+)", Pattern.CASE_INSENSITIVE).matcher(cs);
        if (!m.find()) m = Pattern.compile("<meta[^>]+charset=[\"']?([\\w\\-]+)", Pattern.CASE_INSENSITIVE)
                .matcher(new String(raw, 0, Math.min(raw.length, 4096), StandardCharsets.ISO_8859_1));
        Charset c = StandardCharsets.UTF_8;
        if (m.find()) {
            try {
                c = Charset.forName(m.group(1));
            } catch (Exception ignore) {
            }
        }
        return new String(raw, c);
    }

    /**
     * 去脚本/样式/注释 → 块级标签转换行 → 剥标签 → 解码实体 → 压空白。
     */
    static String toText(String html) {
        String s = DROP.matcher(html).replaceAll("\n");
        s = BLOCK_END.matcher(s).replaceAll("\n");
        s = TAG.matcher(s).replaceAll("");
        s = unescape(s);
        s = SPACES.matcher(s).replaceAll(" ");
        s = BLANKS.matcher(s).replaceAll("\n\n");
        StringBuilder out = new StringBuilder();
        for (String line : s.split("\n")) {
            String l = line.strip();
            if (l.isEmpty()) {
                if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') out.append('\n');
                continue;
            }
            out.append(l).append('\n');
        }
        return out.toString().trim();
    }

    private static String unescape(String s) {
        return s.replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'")
                .replace("&mdash;", "—").replace("&ndash;", "–").replace("&middot;", "·")
                .replace("&amp;", "&");
    }

    private static String brief(String s) {
        if (s == null) return "";
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= 400 ? t : t.substring(0, 400) + "…";
    }

    @Override
    public String name() {
        return "web_fetch";
    }

    @Override
    public String permissionKey() {
        return "web_fetch";
    }

    @Override
    public boolean readOnly() {
        return true;
    }

    @Override
    public ToolDefinition definition() {
        String schema = """
                {"type":"object","properties":{
                  "url":{"type":"string","description":"http(s) 地址。禁止 file:// 等本地协议"},
                  "max_chars":{"type":"integer","description":"正文最多保留字符数，默认 8000，上限 40000"},
                  "timeout_ms":{"type":"integer","description":"超时毫秒，默认 15000，上限 60000"},
                  "mode":{"type":"string","enum":["text","html","status"],"description":"text=抽取正文(默认)；html=原始HTML(截断)；status=只探可达性"}},
                 "required":["url"]}""";
        return new ToolDefinition("web_fetch",
                "抓取网页/接口并返回可读正文（HTML 会自动去掉 script/style/标签，只留文本）。"
                        + " 优先用它代替 `bash curl`：它会把 HTTP 状态码如实回传，域名不可达会直接报错而不是静默返回空。"
                        + " 适合查文档、README、maven metadata、JSON 接口；正文过长会截断并提示。", schema);
    }

    @Override
    public ToolOutput execute(Context ctx) throws Exception {
        String url = ctx.str("url", null);
        if (url == null || url.isBlank()) return ToolOutput.error("缺少 url 参数");
        String mode = ctx.str("mode", "text").toLowerCase();
        int maxChars = Math.min(40_000, Math.max(200, ctx.integer("max_chars", DEFAULT_MAX_CHARS)));
        int timeoutMs = Math.min(60_000, Math.max(1_000, ctx.integer("timeout_ms", DEFAULT_TIMEOUT_MS)));
        ctx.ctx().checkCancelled();

        URI uri;
        try {
            uri = URI.create(url.trim());
        } catch (Exception bad) {
            return ToolOutput.error("URL 无法解析 (ERR_WEB_URL): " + url);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
        if (!scheme.equals("http") && !scheme.equals("https")) {
            return ToolOutput.error("只支持 http/https，拒绝 " + scheme + ":// (ERR_WEB_SCHEME)。读本地文件请用 read_file。");
        }
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase();
        if (ctx.ask() != null && ctx.ask().ask("web_fetch", url) == BaseTool.AskGateway.Verdict.DENY) {
            return ToolOutput.error("该 URL 被权限策略拒绝 (ERR_WEB_DENIED)");
        }

        // 已知不可达的 host 在 TTL 内直接给结论，不再烧一轮等超时
        if ("status".equals(mode) || "text".equals(mode)) {
            String cached = NetReachability.recent(host);
            if (cached != null && cached.contains("不可达")) {
                return ToolOutput.error("本机近期无法访问 " + host + " (ERR_WEB_UNREACHABLE) " + cached
                        + "\n换用可达来源，或直接用你已有的知识回答。");
            }
        }

        long t0 = System.currentTimeMillis();
        HttpResponse<InputStream> res;
        try {
            HttpRequest req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofMillis(timeoutMs))
                    .header("User-Agent", "harness-j/0.1 (agent web_fetch)")
                    .header("Accept", "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8")
                    .GET()
                    .build();
            res = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
        } catch (Exception e) {
            long ms = System.currentTimeMillis() - t0;
            NetReachability.put(host, false, 0, ms);
            return ToolOutput.error("请求失败 (ERR_WEB_UNREACHABLE): " + e.getClass().getSimpleName()
                    + " " + brief(e.getMessage()) + "\nhost=" + host + " 耗时 " + ms + "ms"
                    + "。该域名在本机可能不可达——别再换 URL 反复试，改用可达来源或已有知识。");
        }

        int status = res.statusCode();
        byte[] raw = readCapped(res.body(), MAX_DOWNLOAD_BYTES);
        long ms = System.currentTimeMillis() - t0;
        NetReachability.put(host, status / 100 == 2, status, ms);

        if (status / 100 != 2) {
            return ToolOutput.error("HTTP " + status + " (ERR_WEB_HTTP) " + uri
                    + "\n响应片段: " + brief(decode(raw, res).strip())
                    + "\n[提示] 4xx 多为路径/参数错，5xx 多为对方故障，都别再重试同一 URL。");
        }

        if ("status".equals(mode)) {
            return ToolOutput.ok(host + " 可达", "HTTP " + status + " · " + ms + "ms · "
                    + raw.length + " 字节 · content-type=" + contentType(res));
        }

        String text = "html".equals(mode) ? decode(raw, res) : toText(decode(raw, res));
        String head = "HTTP " + status + " · " + ms + "ms · " + raw.length + "B · " + contentType(res);
        if (text.isBlank()) {
            return ToolOutput.ok(head, "正文为空（可能是纯脚本页面或需要 JS 渲染）。原始字节 "
                    + raw.length + "，可改用 mode=html 看结构。");
        }
        String body = text.length() <= maxChars ? text
                : text.substring(0, maxChars) + "\n\n…（正文已截断，共 " + text.length()
                + " 字符，保留前 " + maxChars + "；需要更多可加大 max_chars 或换更精确的 URL）";
        return ToolOutput.ok(host + uri.getPath(), head + "\n\n" + body);
    }
}
