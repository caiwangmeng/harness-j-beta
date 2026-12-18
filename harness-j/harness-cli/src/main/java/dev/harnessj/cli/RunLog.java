package dev.harnessj.cli;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 运行日志：把 stdout/stderr tee 到 &lt;系统临时目录&gt;/harness/logs/ 下，**每个 session 一个文件**。
 *
 * <p>两种工作模式：
 * <ul>
 *   <li>CLI run/repl：进程只有一个会话，{@link #adoptSession(String)} 把启动文件重命名/合并到
 *       {@code harness-<sid>.log}，全进程后续输出（含未显式打 session 的线程）都进同一文件。</li>
 *   <li>serve：进程同时承载多会话，{@link #setSession(String)} 把当前线程的输出按
 *       {@code harness-<sid>.log} 路由；其余非会话线程留在 {@code harness-<mode>-boot-<ts>.log}。</li>
 * </ul>
 * 文件行带 "时间戳 [out|err]" 前缀并剥离 ANSI 着色码；控制台输出保持原样。
 */
public final class RunLog {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    private static final DateTimeFormatter FILE_TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final Map<String, PrintStream> sessionOut = new ConcurrentHashMap<>();
    private static final ThreadLocal<String> sessionKey = new ThreadLocal<>();
    private static Path logsDir;
    private static Path defaultFile;
    private static PrintStream defaultOut;
    private static volatile boolean adopted;

    private RunLog() {
    }

    /**
     * 幂等安装 tee。返回启动/兜底日志文件路径；失败返回 null 且不影响运行。
     */
    public static synchronized Path install(String mode) {
        if (logsDir != null) return defaultFile;
        Path dir = Path.of(System.getProperty("java.io.tmpdir"), "harness", "logs");
        Path f = dir.resolve("harness-" + mode + "-boot-" + LocalDateTime.now().format(FILE_TS) + ".log");
        try {
            Files.createDirectories(dir);
            defaultOut = newStream(f);
            defaultFile = f;
            logsDir = dir;
            System.setOut(new PrintStream(new Tee(System.out, "out"), true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(new Tee(System.err, "err"), true, StandardCharsets.UTF_8));
            log("===== harness-j mode=" + mode
                    + " pid=" + ProcessHandle.current().pid()
                    + " cwd=" + System.getProperty("user.dir")
                    + " java=" + System.getProperty("java.version") + " =====");
            Runtime.getRuntime().addShutdownHook(new Thread(RunLog::close));
            return f;
        } catch (Exception e) {
            System.err.println("[runlog] 日志初始化失败(忽略): " + e);
            return null;
        }
    }

    /**
     * 单会话模式（CLI run/repl）：把启动文件改名为 {@code harness-<sid>.log}，全进程后续输出都进这一份。
     * 若同名会话文件已存在，则把启动内容追加进去再删 boot 文件，最终保留单一会话文件。
     * 幂等；只在第一次调用时生效。返回会话日志路径；失败返回当前默认路径。
     */
    public static synchronized Path adoptSession(String sid) {
        if (logsDir == null || sid == null || sid.isBlank() || adopted) return defaultFile;
        Path target = logsDir.resolve("harness-" + sanitize(sid) + ".log");
        PrintStream old = defaultOut;
        try {
            // 先把 boot 已有内容并入 target（同 sid 二次启动会保留历史）
            byte[] boot = Files.readAllBytes(defaultFile);
            Files.write(target, boot, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            if (!target.equals(defaultFile)) Files.deleteIfExists(defaultFile);
            defaultOut = newStream(target);
            defaultFile = target;
            adopted = true;
            log("===== adopt session=" + sid + " → " + target + " =====");
        } catch (Exception e) {
            System.err.println("[runlog] adoptSession 失败(忽略): " + e);
        } finally {
            if (old != null && old != defaultOut) {
                try {
                    old.flush();
                    old.close();
                } catch (Exception ignore) {
                }
            }
        }
        return defaultFile;
    }

    /**
     * 多会话模式（serve）：当前线程后续输出落到 {@code harness-<sid>.log}。
     * 同一会话重复调用幂等（共享同一 stream）；不同线程互不影响。返回该会话日志路径。
     */
    public static Path setSession(String sid) {
        if (logsDir == null || sid == null || sid.isBlank()) return defaultFile;
        Path target = logsDir.resolve("harness-" + sanitize(sid) + ".log");
        PrintStream s = sessionOut.computeIfAbsent(sid, k -> {
            try {
                return newStream(target);
            } catch (Exception e) {
                System.err.println("[runlog] 会话日志打开失败(忽略): " + e);
                return null;
            }
        });
        if (s != null) sessionKey.set(sid);
        return target;
    }

    /**
     * 取消当前线程的会话路由（线程归还线程池时防串台）。
     */
    public static void clearSession() {
        sessionKey.remove();
    }

    /**
     * 当前线程实际会落到的文件路径。
     */
    public static Path path() {
        String sid = sessionKey.get();
        if (sid != null) {
            Path p = logsDir == null ? null : logsDir.resolve("harness-" + sanitize(sid) + ".log");
            if (p != null) return p;
        }
        return defaultFile;
    }

    /**
     * 只写文件日志、不回显控制台（供关键节点补充记录）。
     */
    public static void log(String line) {
        PrintStream f = current();
        if (f == null) return;
        synchronized (RunLog.class) {
            f.println(LocalDateTime.now().format(TS) + " [log] " + line);
        }
    }

    private static PrintStream current() {
        String sid = sessionKey.get();
        if (sid != null) {
            PrintStream s = sessionOut.get(sid);
            if (s != null) return s;
        }
        return defaultOut;
    }

    private static PrintStream newStream(Path p) throws IOException {
        return new PrintStream(Files.newOutputStream(p,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND), true, StandardCharsets.UTF_8);
    }

    private static String sanitize(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.';
            sb.append(ok ? c : '_');
        }
        return sb.length() == 0 ? "session" : sb.toString();
    }

    private static synchronized void close() {
        PrintStream f = defaultOut;
        defaultOut = null;
        if (f != null) {
            try {
                f.println(LocalDateTime.now().format(TS) + " [log] ===== process exit =====");
                f.close();
            } catch (Exception ignore) {
            }
        }
        for (Map.Entry<String, PrintStream> e : sessionOut.entrySet()) {
            try {
                PrintStream s = e.getValue();
                if (s != null) {
                    s.println(LocalDateTime.now().format(TS) + " [log] ===== session " + e.getKey() + " exit =====");
                    s.close();
                }
            } catch (Exception ignore) {
            }
        }
        sessionOut.clear();
    }

    /**
     * 字节级 tee：控制台原样透传；文件侧按当前线程的会话路由，行首加时间戳前缀并剥离 ANSI CSI 序列。
     */
    private static final class Tee extends OutputStream {
        private final OutputStream console;
        private final String tag;
        private boolean lineStart = true;
        private int esc = -1; // -1 正常；0 已见 ESC；1 CSI 参数收集中

        Tee(OutputStream console, String tag) {
            this.console = console;
            this.tag = tag;
        }

        @Override
        public void write(int b) throws IOException {
            console.write(b);
            append(b);
        }

        @Override
        public void write(byte[] buf, int off, int len) throws IOException {
            console.write(buf, off, len);
            for (int i = 0; i < len; i++) append(buf[off + i] & 0xFF);
        }

        private void append(int b) {
            synchronized (RunLog.class) {
                PrintStream f = current();
                if (f == null) return;
                if (esc == 0) {
                    if (b == '[') {
                        esc = 1;
                        return;
                    }
                    esc = -1; // 非 CSI：丢弃 ESC，本字节照常
                } else if (esc == 1) {
                    if (b >= 0x40 && b <= 0x7E) esc = -1; // CSI 终止字节，整段剥离
                    return;
                } else if (b == 27) {
                    esc = 0;
                    return;
                }
                if (b == '\n') {
                    f.println();
                    lineStart = true;
                    return;
                }
                if (b == '\r') return;
                if (lineStart) {
                    f.print(LocalDateTime.now().format(TS) + " [" + tag + "] ");
                    lineStart = false;
                }
                f.write(b);
            }
        }

        @Override
        public void flush() throws IOException {
            console.flush();
            PrintStream f = current();
            if (f != null) f.flush();
        }

        @Override
        public void close() throws IOException {
            console.flush();
        }
    }
}
