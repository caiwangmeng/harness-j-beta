package dev.harnessj.probe.agent;

import dev.harnessj.probe.ProbeDefaults;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * 开机自述（进程第一次说话）。
 *
 * <p>回答三个过去没人能回答的问题：
 * <ol>
 *   <li><b>我是被怎么启动的</b>：生效的 JVM 参数只能从 {@code RuntimeMXBean#getInputArguments()} 读。
 *       {@code bin/harness-j:108} 那行 {@code [jvm]} 是 shell 打的，绕过 launcher 直接
 *       {@code java -jar} 就彻底没有；写进这里才有 Java 侧的存证；</li>
 *   <li><b>上次是怎么没的</b>：{@code -XX:+ExitOnOutOfMemoryError} 是硬退出，Java 层 shutdown hook
 *       不保证跑到——所以「有没有 exit 记录」本身就是证据（配合 {@code hs_err}/{@code .hprof} 文件）；</li>
 *   <li><b>崩溃现场有没有人认领</b>：dump 与 hs_err 落在 {@code ~/.harness/logs} 后一直没人看，
 *       下次启动主动报一条，别让它无声涨盘。</li>
 * </ol>
 */
final class BootReport {

    private static final DateTimeFormatter WALL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    /** 只回显与「本机定档」有关的参数，避免把 700 字符的整串参数糊进日志（完整串在快照文件里）。 */
    private static final String[] WATCH = {
            "-Xmx", "-Xms", "-XX:MaxMetaspaceSize", "-XX:MaxDirectMemorySize", "-XX:ReservedCodeCacheSize",
            "-XX:SoftMaxHeapSize", "-XX:G1HeapRegionSize", "-XX:G1PeriodicGCInterval", "-XX:+UseG1GC",
            "-XX:+UseSerialGC", "-XX:+ExitOnOutOfMemoryError", "-XX:+HeapDumpOnOutOfMemoryError",
            "-XX:ErrorFile", "-XX:HeapDumpPath", "-Xlog:gc", "-XX:StartFlightRecording", "-Djava.io.tmpdir",
            "-Djdk.httpclient.keepalive.timeout", "-XX:TieredStopAtLevel"
    };

    private BootReport() {
    }

    static void write(ProbeLog log, ProbeConfig cfg, long startMs) {
        List<String> args = ManagementFactory.getRuntimeMXBean().getInputArguments();
        log.info("boot pid=" + ProbeLog.pid() + " profile=" + cfg.profile()
                + " java=" + System.getProperty("java.version") + " (" + System.getProperty("java.vendor") + ")"
                + " vm=" + System.getProperty("java.vm.name")
                + " os=" + System.getProperty("os.name") + " " + System.getProperty("os.arch")
                + " cpu=" + Runtime.getRuntime().availableProcessors());
        log.info("cwd=" + System.getProperty("user.dir") + " home=" + System.getProperty("user.home"));
        log.info("probe " + cfg.describe() + " file=" + log.file());
        log.info("cmd=" + ProbeLog.brief(System.getProperty("sun.java.command", "?")));

        MemoryUsage h = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        log.info("heap used=" + Alarm.mb(h.getUsed()) + " committed=" + Alarm.mb(h.getCommitted())
                + " max=" + Alarm.mb(h.getMax()) + " runtimeMax=" + Alarm.mb(Runtime.getRuntime().maxMemory()));

        List<String> flags = watched(args);
        log.info("flags(" + flags.size() + "/" + args.size() + ") " + String.join(" ", flags));
        log.info("gcLog=" + firstOf(args, "-Xlog:gc") + " jfr=" + firstOf(args, "-XX:StartFlightRecording")
                + " hsErr=" + firstOf(args, "-XX:ErrorFile"));

        reportPreviousDeath(log, cfg, startMs);
        reportCrashArtifacts(log, cfg, startMs);
        writeState(cfg, startMs);

        if (cfg.console() && cfg.serve()) {
            System.err.println("[probe] 进程自述 → " + log.file());
        }
    }

    private static List<String> watched(List<String> args) {
        List<String> out = new ArrayList<>();
        for (String a : args) {
            for (String w : WATCH) {
                if (a.startsWith(w)) {
                    out.add(a);
                    break;
                }
            }
        }
        return out;
    }

    private static String firstOf(List<String> args, String prefix) {
        for (String a : args) {
            if (a.startsWith(prefix)) return a;
        }
        return "未设置";
    }

    /** 上一次进程没写 exit 记录 = 硬死（kill -9 / OOM 直接退出 / 断电）。这条比任何堆分析都更早提醒人。 */
    private static void reportPreviousDeath(ProbeLog log, ProbeConfig cfg, long startMs) {
        String prev = ProbeLog.readState(cfg.dir());
        if (prev.isBlank()) return;
        Long lastPid = null;
        boolean exited = true;
        String lastBoot = "";
        for (String line : prev.split("\n")) {
            if (line.startsWith("boot pid=")) {
                lastPid = parsePid(line);
                exited = false;
                lastBoot = line.strip();
            } else if (line.startsWith("exit pid=")) {
                exited = true;
            }
        }
        if (exited || lastPid == null) return;
        boolean alive = ProcessHandle.of(lastPid).map(ProcessHandle::isAlive).orElse(false);
        log.warn("上次进程未见正常退出记录: " + lastBoot + (alive ? " (该 pid 仍在运行？)" : " (pid=" + lastPid + " 已不在)")
                + " —— 硬退出（kill -9 / OOM 立即退出 / 机器重启），配合下方崩溃现场看");
    }

    private static Long parsePid(String line) {
        try {
            String s = line.substring("boot pid=".length()).trim();
            int sp = s.indexOf(' ');
            return Long.parseLong(sp > 0 ? s.substring(0, sp) : s);
        } catch (RuntimeException malformed) {
            return null;
        }
    }

    private static void reportCrashArtifacts(ProbeLog log, ProbeConfig cfg, long startMs) {
        Path dir = cfg.dir();
        if (!Files.isDirectory(dir)) return;
        long bytes = 0;
        int n = 0;
        try (DirectoryStream<Path> s = Files.newDirectoryStream(dir)) {
            for (Path p : s) {
                String fn = p.getFileName().toString();
                if (!fn.startsWith(ProbeDefaults.CRASH_GLOB_HSERR) && !fn.endsWith(ProbeDefaults.CRASH_GLOB_HPROF)) continue;
                n++;
                try {
                    long size = Files.size(p);
                    bytes += size;
                    FileTime mt = Files.getLastModifiedTime(p);
                    boolean fresh = mt.toMillis() >= startMs - 60_000L;   // 允许一分钟时钟误差
                    log.warn((fresh ? "本次启动伴随崩溃现场: " : "遗留崩溃现场: ") + fn + " "
                            + Alarm.mb(size) + " @ "
                            + LocalDateTime.ofInstant(Instant.ofEpochMilli(mt.toMillis()), ZoneId.systemDefault())
                            .format(WALL)
                            + (fn.endsWith(".hprof") ? "（heap dump，用 JVisualVM/MAT 打开）"
                            : "（JVM 崩溃日志，尾部有线程与寄存器现场）"));
                } catch (IOException unreadable) {
                    log.warn("崩溃现场文件不可读: " + fn);
                }
            }
        } catch (IOException noDir) {
            return;
        }
        if (n == 0) {
            log.info("崩溃现场: ${dir} 下无 hs_err*/.hprof（JVM 没崩过）".replace("${dir}", dir.toString()));
        } else {
            log.info("崩溃现场合计 " + n + " 个 / " + Alarm.mb(bytes) + "，目录 " + dir);
        }
    }

    /** 状态文件只保留最近一轮 boot/exit，永不增长（它是证据，不是日志）。 */
    private static void writeState(ProbeConfig cfg, long startMs) {
        try {
            Files.createDirectories(cfg.dir());
            Files.writeString(cfg.dir().resolve(ProbeDefaults.LOG_PREFIX + "state"),
                    "boot pid=" + ProbeLog.pid() + " at=" + LocalDateTime.now().format(WALL)
                            + " profile=" + cfg.profile() + " java=" + System.getProperty("java.version")
                            + System.lineSeparator(),
                    StandardCharsets.UTF_8);
        } catch (Throwable ignore) {
            // 写不了状态文件不影响观测本身
        }
    }
}
