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
import java.util.LinkedHashMap;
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
    /** 兜底流归属的会话标签（{@link #adoptSession} 后＝该 sid，否则 {@code boot}）。给尾部读数用。 */
    private static String defaultLabel = "boot";
    /**
     * 进程内出现过的<b>全部</b>会话 id（含已关流的），按登记序。见 {@link #noteSession}。
     *
     * <p>用 {@link java.util.LinkedHashSet} 而不是 {@code ConcurrentHashMap.keySet}：
     * 尾部读数要"报最近活跃的那几个"（见 {@link #tailSummaries} 的有界策略），
     * 无序集合挑出来的可能是随机几个，早期会话反而挤掉真正停住的那个。
     * 代价是并发 add 需要同步——登记点在 setSession/adoptSession，本就低频。
     */
    private static final java.util.Set<String> knownSessions =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());
    /**
     * 是否已收尾关流。
     *
     * <p>关流有<b>两个入口</b>且必须都能跑：{@link dev.harnessj.observability.FlushCoordinator}
     * 的 {@code runlog-close} 步骤（正常退出）、以及 {@link #install} 注册的兜底 hook
     * （装配失败 / coordinator 没跑起来）。shutdown hook 之间是<b>并发启动</b>的，
     * 谁先到位不可控，所以这里做成幂等而不是"判断该谁做"：谁先到谁写尾行并关流，后者空转。
     * 不做幂等的后果是尾行写两遍，或更糟——两个线程同时 close 同一个 PrintStream 把尾行截断。
     */
    private static volatile boolean closed;
    /** 装配层登记的退出收尾序列（见 {@link #onExit}）。 */
    private static volatile Runnable exitHook;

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
            Runtime.getRuntime().addShutdownHook(new Thread(RunLog::closeSafely));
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
            defaultLabel = sid;
            adopted = true;
            noteSession(sid);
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
        noteSession(sid);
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

    /**
     * 只刷不关：把各会话流与兜底流的缓冲落到文件。{@code FlushCoordinator} 的两档收尾都跑这一步。
     *
     * <p>PrintStream 自带 autoFlush（构造时给了 true），所以换行即落；这里补的是<b>没有换行的尾行</b>
     * （进度条、{@code print} 出来的半句）与底层 stream 的缓冲。刷完不关，进程还要继续写。
     *
     * @return 刷了几条流（进 flush 报告，0 表示尚未 install 或全被别的收尾关掉了）
     */
    public static synchronized int flushStreams() {
        int n = 0;
        if (defaultOut != null) {
            try {
                defaultOut.flush();
                n++;
            } catch (Exception ignore) {
            }
        }
        for (PrintStream s : sessionOut.values()) {
            try {
                if (s != null) {
                    s.flush();
                    n++;
                }
            } catch (Exception ignore) {
            }
        }
        return n;
    }

    /**
     * 登记一个会话（幂等）。{@link #setSession} 会自动调；{@link #adoptSession} 走同一份集合。
     *
     * <p><b>为什么需要这张表</b>：{@link #sessionOut} 在 {@link #close()} 时被 {@code clear()} 掉了，
     * 而尾部读数恰好是在关流<b>之前</b>、由同一个收尾序列里的 report 步骤要的 —— 若两处顺序被
     * 后来的改动打乱（hook 抢先关流，再跑 report），按 sessionOut 遍历会读出<b>空表</b>，
     * 表现为"退出记录里永远没有日志尾部"这种最难发现的静默失效。按会话名读文件则与流的生命周期无关。
     */
    public static void noteSession(String sid) {
        if (sid != null && !sid.isBlank()) knownSessions.add(sid);
    }

    /**
     * 每个会话日志的尾部读数（进程退出记录 {@code process_exit} 的 {@code logTails} 字段）。
     *
     * <p>为什么要尾部而不是内容摘要：stop 之后最常被问的是"它停在哪一步"，答案就是该会话文件的
     * 最后一行；而"多大字节"用来判断这个会话究竟有没有在跑（只有启动横幅 = 没进去）。
     *
     * @return {@code 标签 → {bytes, file, last}}；未 install 返回空表
     */
    public static synchronized Map<String, Object> tailSummaries(int maxChars) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (logsDir == null) return out;
        // 兜底流（非会话线程的输出）也进来：serve 里"run 之外发生了什么"（HTTP 异常、探针噪声）只在它里面。
        collectTail(defaultFile, defaultLabel, out, maxChars);
        // 有界：跑了几天的 serve 攒过上百个会话，每个都要 open+读尾部就变成退出时的一次全目录扫描，
        // 而收尾预算只有几秒。只报最近登记的 N 个（knownSessions 用 LinkedHashSet 保登记序），
        // 超出记一条汇总 —— 与"静默漏掉"的区别是：读的人知道少了多少。
        java.util.List<String> all = new java.util.ArrayList<>(knownSessions);
        int cap = dev.harnessj.common.FlushDefaults.DEF_LOG_TAIL_MAX_SESSIONS;
        int from = Math.max(0, all.size() - cap);
        for (int i = from; i < all.size(); i++) {
            String sid = all.get(i);
            if (sid.equals(defaultLabel)) continue;   // 单会话模式下它就是兜底流本身，别记两遍
            collectTail(logsDir.resolve("harness-" + sanitize(sid) + ".log"), sid, out, maxChars);
        }
        if (from > 0) {
            Map<String, Object> om = new LinkedHashMap<>();
            om.put("sessions", from);
            om.put("note", "只报最近 " + cap + " 个会话的尾部");
            out.put("_omitted", om);
        }
        return out;
    }

    /**
     * 只读文件<b>尾部一段字节</b>，不逐行扫全文件。
     *
     * <p>为什么这么抠：serve 的会话日志在长任务里能到几十 MB（工具输出全 tee 进来），
     * 而收尾预算只有 3s，逐行 {@code readLine} 数行数等于把退出时间押在一个报表字段上。
     * 尾部窗口够回答唯一被问的那个问题——"它停在哪一行"，行数换成字节数（同样能判"这个会话
     * 到底有没有输出过"），成本恒定与文件大小无关。
     */
    private static void collectTail(Path f, String key, Map<String, Object> out, int maxChars) {
        if (f == null) return;
        try {
            if (!Files.isRegularFile(f)) return;
            long size = Files.size(f);
            int win = (int) Math.min(size, dev.harnessj.common.FlushDefaults.DEF_LOG_TAIL_BYTES);
            String last = "";
            if (win > 0) {
                byte[] buf = new byte[win];
                try (var ch = java.nio.channels.FileChannel.open(f, StandardOpenOption.READ)) {
                    int off = 0;
                    while (off < win) {
                        int r = ch.read(java.nio.ByteBuffer.wrap(buf, off, win - off), size - win + off);
                        if (r <= 0) break;
                        off += r;
                    }
                }
                // \R = Unicode 换行族（\n / \r\n / \r 都算），日志尾部混进 CR 也不会漏掉最后一行
                String[] lines = new String(buf, 0, win, StandardCharsets.UTF_8).split("\\R");
                for (int i = lines.length - 1; i >= 0; i--) {
                    if (!lines[i].isBlank()) {
                        last = lines[i];
                        break;
                    }
                }
            }
            String lead = last.length() <= maxChars ? last : last.substring(0, maxChars) + "…";
            // LinkedHashMap 而不是 Map.of：这份数据要进 event 表的 JSON，
            // 而 Map.of 的迭代序按 hash 定、会随 key 内容抖 —— 同一进程重启两次，
            // 两条 process_exit 的 payload 就会因字段顺序不同而没法直接 diff（CR-1.4 稳定关键字）。
            out.put(key, tail(size, f.getFileName().toString(), lead));
        } catch (Exception bad) {
            out.put(key, tail(-1L, f.getFileName() == null ? "?" : f.getFileName().toString(),
                    "读取失败:" + bad.getClass().getSimpleName()));
        }
    }

    /** 尾部读数三元组，字段序固定：bytes → file → last。 */
    private static Map<String, Object> tail(long bytes, String file, String last) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("bytes", bytes);
        m.put("file", file);
        m.put("last", last);
        return m;
    }

    /**
     * 由统一收尾出口调用的关流入口。
     *
     * <p>与兜底 hook 走的是同一个幂等 {@link #close()}，区别只在归因：coordinator 走到这一步
     * 说明收尾链路正常推进（报告已落库），此时关流才是"有记录的干净退出"。
     *
     * @return {@code "already"} 表示兜底 hook 抢先把流关了（收尾顺序被打乱，报告里要如实反映）；
     *         否则返回实际关掉的流数量描述
     */
    public static String closeByFlusher() {
        if (closed) return "already(hook 抢先)";
        return close();
    }

    /**
     * 挂上"进程退出时要做的收尾"（装配层用，典型是 flusher 的 PROCESS_EXIT 一档）。
     *
     * <p><b>为什么由日志类来跑这段回调</b>：{@code install()} 注册的是本进程<b>唯一</b>一个
     * shutdown hook（RunLog 本来就有一个），而 shutdown hook 之间<b>并发启动、顺序不可控</b>。
     * 若各组件各自 addShutdownHook，就可能出现"先把日志流关了，才开始写收尾报告"——
     * 报告那几行 INFO 只进控制台、进不了会话文件，事后翻库翻不到、翻文件也翻不到。
     * 现在把整条退出序列收进同一个线程里按序跑（封观测 → 落报告 → 刷流 → 关流 → checkpoint），
     * 本类的 {@link #close()} 退化成"没人接管时"的兜底。
     *
     * <p>只挂一次（后到覆盖前者）：一个进程只有一个退出序列，多 App（bench）各自挂会互相顶掉——
     * 那正是 bench 想要的，因为它每个 App 都是独立的 {@code --mem} store，收尾本就是空转。
     *
     * @param hook 可为 null（表示不接管，回到本类自己关流的兜底）
     */
    public static synchronized void onExit(Runnable hook) {
        exitHook = hook;
    }

    /**
     * 进程唯一的 shutdown hook 入口。三步都幂等，顺序固定：
     * ① 跑装配层登记的收尾序列（flush：封观测 → 落报告 → 刷流 → 关后端 → checkpoint → 关流）；
     * ② 无论它有没有跑成，再兜一次 {@code Logs.shutdown()} 收尾 log4j2 的 bufferedIO。
     * 第 ② 步不能省：探针现在会把关闭权让给核心（{@code harness.log.owner=core}，
     * 见 ProbeDefaults.PROP_LOG_OWNER），万一 flush 中途炸了，没人关后端就丢掉尾部若干行——
     * 而那正是最需要看日志的时刻；
     * ③ 确保自己的 tee 流被关闭。
     */
    private static void closeSafely() {
        Runnable h = exitHook;
        if (h != null) {
            try {
                h.run();
            } catch (Throwable bad) {
                // 收尾序列自己炸了：日志仍要关掉，否则缓冲里的内容整段丢失。
                System.err.println("[runlog] 退出收尾异常（仍会关闭日志）: " + bad);
            }
        }
        try {
            dev.harnessj.log.Logs.shutdown();   // 幂等：flush 正常跑完时这步是空转
        } catch (Throwable ignore) {
            // 门面已关或不在 classpath：无进一步手段，不再出声（此刻流可能已经关了）。
        }
        close();
    }

    /**
     * 写退出尾行并关闭所有流。幂等 + 同步：两条入口（coordinator 步骤 / shutdown hook）
     * 并发到达时只做一次。
     *
     * @return 本次实际关掉的流条数描述（0 = 已被别处关过或压根没 install）
     */
    private static synchronized String close() {
        if (closed) return "already";
        closed = true;
        int count = 0;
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
                    count++;
                }
            } catch (Exception ignore) {
            }
        }
        int n = count + (f != null ? 1 : 0);
        sessionOut.clear();
        return "closed=" + n;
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
