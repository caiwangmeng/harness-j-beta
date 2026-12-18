package dev.harnessj.log;

import java.util.regex.Pattern;

/**
 * 脱敏工具（详细设计 §7.2「任何 HTTP 录制/调试日志对 Authorization/apiKey/query redact」）。
 *
 * <p>刻意做成纯静态、无配置、可被门面与各实现共用；调用点在拼日志参数时显式使用，
 * 避免每行日志都做正则扫描的性能代价。
 */
public final class Redaction {

    public static final String MARK = "[redact]";

    /** 机密键名（大小写不敏感、支持 snake/camel、JSON 引号与 {@code :}/{@code =} 两种分隔）。 */
    private static final Pattern SECRET_KEY = Pattern.compile(
            "(?i)\\b(\"?'?(?:authorization|proxy-authorization|api[-_]?key|apikey|access[-_]?token"
                    + "|refresh[-_]?token|x-api-key|client[-_]?secret|password|passwd|secret|token)'?\"?"
                    + "\\s*[=:]\\s*)(\"?)(?:bearer\\s+\\S+|basic\\s+\\S+|[^\\s\"',;}&]+)");

    /** URL query/fragment 里的机密参数。 */
    private static final Pattern SECRET_QUERY = Pattern.compile(
            "(?i)([?&](?:access_token|api_key|apikey|key|token|secret|sig|signature)=)([^&#\\s]+)");

    private static final Pattern BEARER = Pattern.compile("(?i)\\b(bearer|basic)\\s+[A-Za-z0-9._~+/=-]{8,}");

    private Redaction() {
    }

    /**
     * 值级脱敏：键名命中机密表时返回 {@link #MARK}，否则原值。用于 tag/维度落日志前的预判。
     */
    public static Object value(String key, Object value) {
        if (key == null || value == null) return value;
        String k = key.toLowerCase().replace("-", "_");
        return (k.contains("key") || k.contains("token") || k.contains("secret") || k.contains("password")
                || k.endsWith("authorization")) ? MARK : value;
    }

    /**
     * 文本级脱敏：{@code "api_key":"sk-…"}、{@code Authorization: Bearer …}、query 参数。
     *
     * <p>顺序：query → 键值 → 独立 Bearer。三步都幂等，可重复调用。
     */
    public static String text(String s) {
        if (s == null || s.isEmpty()) return s;
        String out = s;
        if (out.indexOf('?') >= 0) out = SECRET_QUERY.matcher(out).replaceAll("$1" + MARK);
        if (out.indexOf('=') >= 0 || out.indexOf(':') >= 0) out = SECRET_KEY.matcher(out).replaceAll("$1$2" + MARK);
        if (out.toLowerCase().contains("bearer ") || out.toLowerCase().contains("basic ")) {
            out = BEARER.matcher(out).replaceAll(m -> m.group(1) + " " + MARK);
        }
        return out;
    }

    /** URL 脱敏：丢掉 query/fragment，只留 scheme://host/path——排障够用且不会带出密钥。 */
    public static String url(String raw) {
        if (raw == null) return "null";
        int cut = raw.length();
        int q = raw.indexOf('?');
        if (q >= 0) cut = Math.min(cut, q);
        int h = raw.indexOf('#');
        if (h >= 0) cut = Math.min(cut, h);
        return raw.substring(0, cut);
    }

    /** 截断长文本（工具输出、请求体），并标注被截掉的长度。 */
    public static String truncate(String s, int max) {
        if (s == null) return "null";
        if (s.length() <= max) return s;
        return s.substring(0, max) + "…(+" + (s.length() - max) + " chars)";
    }
}
