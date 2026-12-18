package dev.harnessj.probe.agent;

import dev.harnessj.probe.ProbeDefaults;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 探针自述文件的写入器（{@code probe-<pid>.log}）。
 *
 * <p>刻意<b>不</b>走 {@code dev.harnessj.log} 门面，两条硬理由：
 * <ol>
 *   <li>预主阶段门面尚未绑定，而 log4j2 的 Console appender 是在首次写入时才抓住当时的
 *       {@code System.err}；{@code RunLog.install()} 之后才替换成 tee——早一步绑流，
 *       全进程的日志就会从会话文件里消失（比少几条日志严重得多）；</li>
 *   <li>探针必须能在 {@code HARNESS_LOG_PROVIDER=none} 时照常工作：观测组件不该被它观测的东西关掉。</li>
 * </ol>
 *
 * <p>线程安全（采样线程 + 各业务的未捕获异常线程会并发写），且<b>任何 IO 失败只降级为不再写</b>，
 * 绝不抛给调用方。超 {@link ProbeDefaults#DEF_LOG_MAX_BYTES} 时轮转一次（.1 覆盖），
 * 探针自己不能成为磁盘故障源。
 */
final class ProbeLog {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    private final Path file;
    private final Object lock = new Object();
    private BufferedWriter w;
    private long bytes;
    private boolean dead;

    private ProbeLog(Path file, BufferedWriter w, long bytes) {
        this.file = file;
        this.w = w;
        this.bytes = bytes;
    }

    static ProbeLog open(ProbeConfig cfg) {
        Path f = cfg.dir().resolve(ProbeDefaults.LOG_PREFIX + pid() + ProbeDefaults.LOG_SUFFIX);
        try {
            Files.createDirectories(cfg.dir());
            long size = Files.isRegularFile(f) ? Files.size(f) : 0L;
            if (size > ProbeDefaults.DEF_LOG_MAX_BYTES) {
                Files.move(f, cfg.dir().resolve(f.getFileName() + ".1"), StandardCopyOption.REPLACE_EXISTING);
                size = 0L;
            }
            BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(
                    Files.newOutputStream(f, StandardOpenOption.CREATE, StandardOpenOption.APPEND),
                    StandardCharsets.UTF_8), 8192);
            return new ProbeLog(f, bw, size);
        } catch (Throwable cannotOpen) {
            return new ProbeLog(f, null, 0L);   // 打不开就静默不写；探针缺席比启动失败好
        }
    }

    static long pid() {
        return ProcessHandle.current().pid();
    }

    Path file() {
        return file;
    }

    long bytes() {
        return bytes;
    }

    void info(String msg) {
        write("INFO ", msg);
    }

    void warn(String msg) {
        write("WARN ", msg);
    }

    void error(String msg) {
        write("ERROR", msg);
    }

    /** 一行的唯一出口：{@code ts LEVEL [harness-probe] msg}，与门面同形便于同一套 grep。 */
    void write(String level, String msg) {
        if (dead || w == null) return;
        String line = LocalDateTime.now().format(TS) + " " + level + " [" + ProbeDefaults.THREAD_NAME + "] "
                + msg.replace('\n', ' ') + System.lineSeparator();
        synchronized (lock) {
            try {
                w.write(line);
                w.flush();
                bytes += line.length();
            } catch (Throwable io) {
                dead = true;      // 写坏了就停手，不做重试刷屏
            }
        }
    }

    /**
     * 有界栈输出：最多 {@code maxFrames} 帧 + cause 链两层。
     * 不用 {@code printStackTrace(StringWriter)}——未捕获异常可能正是 OOM，此时大缓冲是二次事故。
     */
    void stack(Throwable t, int maxFrames) {
        if (t == null) return;
        Throwable cur = t;
        for (int depth = 0; cur != null && depth < 3; depth++, cur = cur.getCause()) {
            write("ERROR", "  at " + cur.getClass().getName() + ": " + brief(cur.getMessage())
                    + (cur.getCause() != null ? " (caused by 下层已截)" : ""));
            StackTraceElement[] fr = cur.getStackTrace();
            int n = Math.min(maxFrames, fr.length);
            for (int i = 0; i < n; i++) write("ERROR", "    " + fr[i]);
            if (fr.length > n) write("ERROR", "    ... " + (fr.length - n) + " more");
        }
    }

    static String brief(String s) {
        if (s == null) return "(无 message)";
        String one = s.replace('\n', ' ');
        return one.length() <= 240 ? one : one.substring(0, 240) + "…";
    }

    void close() {
        synchronized (lock) {
            if (w == null) return;
            try {
                w.flush();
                w.close();
            } catch (Throwable ignore) {
                // 收尾失败无需报告：进程正在退出
            }
            w = null;
        }
    }

    /** 追加到 {@code probe.state}（上次退出是否干净，靠它判断——OOM 硬退出不会跑 shutdown hook）。 */
    static void appendState(Path dir, String line) {
        try {
            Files.createDirectories(dir);
            Files.writeString(dir.resolve(ProbeDefaults.LOG_PREFIX + "state"),
                    line + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Throwable ignore) {
        }
    }

    static String readState(Path dir) {
        try {
            Path p = dir.resolve(ProbeDefaults.LOG_PREFIX + "state");
            if (!Files.isRegularFile(p)) return "";
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (Throwable ignore) {
            return "";
        }
    }
}
