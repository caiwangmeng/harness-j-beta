package dev.harnessj.log;

import java.util.Arrays;
import java.util.Map;

/**
 * 消息渲染（{@code &#123;} 占位 + 维度后缀）。门面统一渲染，所有实现拿到的都是最终字符串，
 * 保证内置 simple 与 log4j2 输出口径一致。
 *
 * <p>规则：
 * <ul>
 *   <li>{@code &#123;} 依序吞参数；{@code \&#123;&#125;} 转义为字面量 {@code &#123;&#125;}；槽位不够时原样保留；</li>
 *   <li>参数多于槽位且末位是 {@link Throwable} → 该参数当异常，不进消息；</li>
 *   <li>槽位用尽仍有非异常参数 → 原样追加在末尾（临时调试不丢信息）；</li>
 *   <li>渲染只在 {@code isEnabled} 通过后发生——主循环内零无效字符串拼接靠的就是这一点。</li>
 * </ul>
 */
public final class LogFmt {

    private LogFmt() {
    }

    public static int slots(String fmt) {
        if (fmt == null) return 0;
        int n = 0;
        for (int i = 0; i + 1 < fmt.length(); i++) {
            if (isLiteral(fmt, i)) i += 2;              // \{} 是字面量，不占槽位
            else if (fmt.charAt(i) == '{' && fmt.charAt(i + 1) == '}') n++;
        }
        return n;
    }

    /** 转义写法 {@code \&#123;&#125;} → 字面量 {@code &#123;&#125;}。 */
    private static boolean isLiteral(String fmt, int i) {
        return fmt.charAt(i) == '\\' && fmt.startsWith("{}", i + 1);
    }

    /** 按占位/参数数量关系判定末位参数是否该当异常（与 {@link #format} 同一套规则）。 */
    public static Throwable trailingError(String fmt, Object[] args) {
        if (args == null || args.length == 0) return null;
        Object last = args[args.length - 1];
        if (!(last instanceof Throwable t)) return null;
        return slots(fmt) < args.length ? t : null;
    }

    public static String format(String fmt, Object[] args) {
        if (fmt == null) return "null";
        if (args == null || args.length == 0) return fmt;
        int usable = args.length;
        if (trailingError(fmt, args) != null) usable--;
        StringBuilder sb = new StringBuilder(fmt.length() + 32);
        int ai = 0;
        for (int i = 0; i < fmt.length(); i++) {
            char c = fmt.charAt(i);
            if (isLiteral(fmt, i)) {
                sb.append("{}");
                i += 2;
                continue;
            }
            if (c == '{' && i + 1 < fmt.length() && fmt.charAt(i + 1) == '}') {
                sb.append(ai < usable ? stringify(args[ai++]) : "{}");
                i++;
                continue;
            }
            sb.append(c);
        }
        while (ai < usable) {
            sb.append(' ').append(stringify(args[ai++]));
        }
        return sb.toString();
    }

    /** 维度对 → {@code  k=v} 尾巴（null 值跳过；机密键名由调用侧先行 {@link Redaction#value}）。 */
    public static void appendTags(StringBuilder sb, Map<String, Object> tags) {
        if (tags == null || tags.isEmpty()) return;
        for (var e : tags.entrySet()) {
            if (e.getValue() == null) continue;
            sb.append(' ').append(e.getKey()).append('=').append(stringify(e.getValue()));
        }
    }

    private static String stringify(Object v) {
        if (v == null) return "null";
        if (v instanceof String s) return s;
        if (v instanceof Object[] a) return Arrays.toString(a);
        return String.valueOf(v);
    }
}
