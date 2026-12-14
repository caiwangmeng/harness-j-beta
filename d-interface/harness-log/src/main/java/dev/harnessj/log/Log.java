package dev.harnessj.log;

import dev.harnessj.log.spi.LogProvider;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 业务代码唯一可见的日志入口。<b>不要 import 任何 log4j2 的类</b>——实现由
 * {@link dev.harnessj.log.spi.LogProvider} 在运行期绑定（见 {@link Logs}）。
 *
 * <pre>
 * private static final Log log = Logs.get(AgentEngine.class);
 * log.info("compaction start reason={} prompt={} watermark={}", reason, before, watermark);
 * log.warn(t, "snapshot track failed dir={}", dir);
 * Log s = log.with("session", sid).with("turn", turn);   // 维度：不可变视图，虚拟线程安全
 * s.debug("overflow check estimated={}", estimated);
 * </pre>
 *
 * <p>维度刻意不用 MDC/ThreadLocal：本项目 EventBus 用虚拟线程派发，ThreadLocal 会丢且每线程一份开销；
 * {@link #with} 返回不可变视图，可塞进 {@code Ctx} 显式传递。
 *
 * <p>门控两级取交集：门面 {@link Levels}（{@code HARNESS_LOG=info,dev.harnessj.context=debug}）
 * 与实现方自身配置。级别不通过时<b>不做任何字符串构造</b>。
 */
public final class Log {

    /** 空实现（测试与 {@code harness.log.provider=none} 用）。 */
    public static final Log NOOP = new Log("noop", Map.of());

    private final String name;
    private final Map<String, Object> tags;

    Log(String name, Map<String, Object> tags) {
        this.name = name;
        this.tags = tags;
    }

    /**
     * 实现每次现取，不在构造时钉死：logger 普遍被业务类当 static final 持有，
     * 若绑死首次解析到的实现，运行期 {@code Logs.use(...)}/{@code harness.log.provider} 就再也切不动了。
     */
    private LogProvider provider() {
        return Logs.current();
    }

    public String name() {
        return name;
    }

    /**
     * 门控：门面级别（{@link Levels}，读的是当前值——运行期 {@code --log-level} 立即对所有
     * 已存在的 logger 与 {@link #with} 视图生效）∩ 实现方自身配置。
     */
    public boolean isEnabled(Level level) {
        return Levels.get().enabled(name, level) && provider().enabled(name, level);
    }

    public boolean isInfoEnabled() {
        return isEnabled(Level.INFO);
    }

    public boolean isWarnEnabled() {
        return isEnabled(Level.WARN);
    }

    public boolean isTraceEnabled() {
        return isEnabled(Level.TRACE);
    }

    public boolean isDebugEnabled() {
        return isEnabled(Level.DEBUG);
    }

    public void trace(String fmt, Object... args) {
        write(Level.TRACE, fmt, args);
    }

    public void debug(String fmt, Object... args) {
        write(Level.DEBUG, fmt, args);
    }

    public void info(String fmt, Object... args) {
        write(Level.INFO, fmt, args);
    }

    public void warn(String fmt, Object... args) {
        write(Level.WARN, fmt, args);
    }

    public void error(String fmt, Object... args) {
        write(Level.ERROR, fmt, args);
    }

    /** 显式带异常（异常不进消息渲染）。 */
    public void warn(Throwable error, String fmt, Object... args) {
        write(Level.WARN, error, fmt, args);
    }

    public void error(Throwable error, String fmt, Object... args) {
        write(Level.ERROR, error, fmt, args);
    }

    /** 附加一个维度，返回新视图。键名命中机密（key/token/secret/…）时自动脱敏。 */
    public Log with(String key, Object value) {
        Map<String, Object> next = new LinkedHashMap<>(tags);
        next.put(key, Redaction.value(key, value));
        return new Log(name, ordered(next));
    }

    public Log with(Map<String, Object> dims) {
        Log out = this;
        for (var e : dims.entrySet()) out = out.with(e.getKey(), e.getValue());
        return out;
    }

    public Log session(String sessionId) {
        return with("session", sessionId);
    }

    /** 重命名 logger（例如把同一条线收进 {@code dev.harnessj.compaction} 便于按前缀调级别）。 */
    public Log named(String newName) {
        return new Log(newName, tags);
    }

    private void write(Level level, String fmt, Object[] args) {
        write(level, LogFmt.trailingError(fmt, args), fmt, args);
    }

    private void write(Level level, Throwable error, String fmt, Object[] args) {
        if (!isEnabled(level)) return;
        String msg = Redaction.text(LogFmt.format(fmt, args));
        try {
            provider().write(name, level, tags, msg, error);
        } catch (Throwable ignore) {
            // 观测失败绝不阻断主循环（与引擎既有 event 写入的 try/ignore 同策略）。
        }
    }

    private static Map<String, Object> ordered(Map<String, Object> src) {
        return java.util.Collections.unmodifiableMap(new LinkedHashMap<>(src));
    }
}
