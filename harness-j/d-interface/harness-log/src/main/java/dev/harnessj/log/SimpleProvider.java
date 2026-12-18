package dev.harnessj.log;

import dev.harnessj.log.spi.LogProvider;

import java.io.PrintStream;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Map;

/**
 * 内置兜底实现（stderr）。没有 log4j2 jar、或绑定失败、或 {@code harness.log.provider=simple} 时用它，
 * 保证「工程永远有日志」而不引入硬依赖。
 *
 * <p>格式：{@code 2026-12-14 09:12:33.481 INFO  [main] engine.AgentEngine - msg sid=x turn=3}
 */
public final class SimpleProvider implements LogProvider {

    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(ZoneId.systemDefault());

    private final PrintStream out;

    public SimpleProvider() {
        this(System.err);
    }

    public SimpleProvider(PrintStream out) {
        this.out = out;
    }

    @Override
    public String id() {
        return "simple";
    }

    @Override
    public int priority() {
        return 0;
    }

    @Override
    public boolean enabled(String logger, Level level) {
        return Levels.get().enabled(logger, level);
    }

    @Override
    public void write(String logger, Level level, Map<String, Object> tags, String message, Throwable error) {
        StringBuilder sb = new StringBuilder(96);
        sb.append(TS.format(Instant.now())).append(" ").append(pad(level.name())).append(" [")
                .append(Thread.currentThread().getName()).append("] ")
                .append(shorten(logger)).append(" - ").append(message);
        LogFmt.appendTags(sb, tags);
        synchronized (out) {
            out.println(sb);
            if (error != null) error.printStackTrace(out);
        }
    }

    @Override
    public String describe() {
        return "simple(stderr)";
    }

    private static String pad(String s) {
        return s.length() >= 5 ? s : s + " ".repeat(5 - s.length());
    }

    /** {@code dev.harnessj.engine.AgentEngine} → {@code engine.AgentEngine}，短行好读。 */
    private static String shorten(String logger) {
        if (logger == null) return "-";
        int i = logger.lastIndexOf('.');
        if (i <= 0) return logger;
        int j = logger.lastIndexOf('.', i - 1);
        return j < 0 ? logger : logger.substring(j + 1);
    }
}
