package dev.harnessj.log;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 级别门控（门面侧，先于实现侧生效）。来源优先级：{@code -Dharness.log.level} → 环境变量
 * {@code HARNESS_LOG} → {@code harness.log.provider} 同级配置 → 默认 {@link #DEF_LEVEL}。
 *
 * <p>语法：{@code info} 或 {@code info,dev.harnessj.engine=debug,dev.harnessj.llm=trace}；
 * 键为 logger 名前缀，<b>最长前缀赢</b>；{@code *} 与省略键等价于全局默认。
 *
 * <p>为什么要这一层：实现方（log4j2）自带配置文件，但排障时最常用的动作是「临时把压缩这条线调到
 * debug 再跑一遍」，改环境变量比改 xml 快，且对内置 simple 实现同样有效。
 */
public final class Levels {

    public static final Level DEF_LEVEL = Level.INFO;
    static final String PROP_LEVEL = "harness.log.level";
    static final String ENV_LEVEL = "HARNESS_LOG";

    private static volatile Levels current = load(null);

    private final Level def;
    /** 前缀 → 级别，按前缀长度降序（保证最长匹配）。 */
    private final Map<String, Level> prefixes;

    private Levels(Level def, Map<String, Level> prefixes) {
        this.def = def;
        this.prefixes = prefixes;
    }

    public static Levels get() {
        return current;
    }

    /** 用显式 spec 覆盖（CLI {@code --log-level}）；传 null 回到属性/环境变量来源。 */
    public static synchronized void reconfigure(String spec) {
        current = load(spec);
    }

    /** 非法字段忽略并在返回值里报告，避免一个拼错的级别名让日志静默失效。 */
    public static String apply(String spec) {
        Levels before = current;
        reconfigure(spec);
        return before.describe() + " → " + current.describe();
    }

    private static Levels load(String spec) {
        String s = spec != null ? spec : System.getProperty(PROP_LEVEL, System.getenv(ENV_LEVEL));
        Level def = DEF_LEVEL;
        Map<String, Level> raw = new LinkedHashMap<>();
        if (s != null && !s.isBlank()) {
            for (String piece : s.split("[,;]")) {
                String p = piece.trim();
                if (p.isEmpty()) continue;
                int eq = p.indexOf('=');
                String key;
                String val;
                if (eq < 0) {
                    key = "*";
                    val = p;
                } else {
                    key = p.substring(0, eq).trim();
                    val = p.substring(eq + 1).trim();
                }
                Level lv = Level.parse(val);
                if (lv == null) continue;
                if (key.isEmpty() || key.equals("*")) def = lv;
                else raw.put(key, lv);
            }
        }
        Map<String, Level> sorted = new LinkedHashMap<>();
        raw.entrySet().stream()
                .sorted((a, b) -> Integer.compare(b.getKey().length(), a.getKey().length()))
                .forEach(e -> sorted.put(e.getKey(), e.getValue()));
        return new Levels(def, sorted);
    }

    public Level effective(String logger) {
        if (logger != null) {
            for (var e : prefixes.entrySet()) {         // 已按长度降序 → 首个命中即最长前缀
                if (logger.startsWith(e.getKey())) return e.getValue();
            }
        }
        return def;
    }

    public boolean enabled(String logger, Level level) {
        if (level == null) return false;
        Level gate = effective(logger);
        return gate != Level.OFF && gate.includes(level);
    }

    /** 全局最低可输出级别（实现方用它做粗过滤，省掉不可能输出的渲染）。 */
    public Level minimum() {
        Level m = def;
        for (Level lv : prefixes.values()) if (lv.severity() > m.severity()) m = lv;
        return m;
    }

    public String describe() {
        StringBuilder sb = new StringBuilder("level=").append(def);
        for (var e : prefixes.entrySet()) sb.append(", ").append(e.getKey()).append('=').append(e.getValue());
        return sb.toString();
    }
}
