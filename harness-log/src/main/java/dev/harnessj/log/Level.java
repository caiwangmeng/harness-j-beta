package dev.harnessj.log;

/**
 * 日志级别（门面自有枚举，绝不复用任何实现框架的级别类型）。
 *
 * <p>数值语义与 Apache Log4j2 / SLF4J 对齐，便于映射：TRACE=600 DEBUG=500 INFO=400 WARN=300 ERROR=200 OFF=0。
 */
public enum Level {

    OFF(0),
    ERROR(200),
    WARN(300),
    INFO(400),
    DEBUG(500),
    TRACE(600);

    private final int severity;

    Level(int severity) {
        this.severity = severity;
    }

    public int severity() {
        return severity;
    }

    /** 本级别是否会输出 level 的目标（本级别严重度 ≥ 目标严重度）。 */
    public boolean includes(Level target) {
        return this.severity >= target.severity;
    }

    /**
     * 宽松解析：{@code info}/{@code INFO}/{@code 400}；无法识别返回 null（调用方决定忽略还是报错）。
     */
    public static Level parse(String s) {
        if (s == null) return null;
        String v = s.trim();
        if (v.isEmpty()) return null;
        if (v.chars().allMatch(Character::isDigit)) {
            int n = Integer.parseInt(v);
            for (Level l : values()) if (l.severity == n) return l;
            return null;
        }
        for (Level l : values()) if (l.name().equalsIgnoreCase(v)) return l;
        return null;
    }
}
