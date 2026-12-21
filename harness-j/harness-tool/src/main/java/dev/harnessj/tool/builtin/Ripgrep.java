package dev.harnessj.tool.builtin;

import dev.harnessj.common.RepoPaths;
import dev.harnessj.common.ToolDefaults;
import dev.harnessj.ctx.Ctx;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * ripgrep 执行适配层：二进制定位 + 有界流式跑法。[OC core/ripgrep.ts:98-152]
 *
 * <p><b>不靠超时兜底，靠够数即杀。</b>rg 的 stdout 是行流：读满 limit+1 行就 break 并销毁子进程，
 * 于是百万文件的仓库里 glob 也是毫秒级返回，而不是"扫完整棵树再截断"。
 * 外层再挂一个 watchdog 定时强杀，兜住"子进程一直不吐行"的静默卡死——
 * 这是 bash 里跑 find 会一路撞满 120s 的根因（reader 只读不截流，进程不会自己结束）。
 */
public final class Ripgrep {

    private static final dev.harnessj.log.Log log = dev.harnessj.log.Logs.get(Ripgrep.class);

    /** 空串 = 已探测过且本机确实没有 rg（只探测一次，不反复 which）。 */
    private static volatile String bin;

    private static final ScheduledExecutorService WATCHDOG =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "rg-watchdog");
                t.setDaemon(true);
                return t;
            });

    /**
     * 一次有界执行的产物。{@code truncated}=行数撞到 limit；{@code timedOut}=watchdog 开火；
     * {@code partial}=rg 以 2 退出（部分文件读不了，结果仍可用）。
     */
    public record Run(List<String> lines, boolean truncated, boolean timedOut, boolean cancelled,
                      boolean partial, int exitCode, String stderr) {
    }

    private Ripgrep() {
    }

    /** 返回 rg 可执行文件路径，找不到返回 null（调用方须有纯 Java 兜底）。 */
    public static String binary() {
        String b = bin;
        if (b == null) {
            synchronized (Ripgrep.class) {
                if (bin == null) bin = probe();
                if (bin.isEmpty())
                    log.warn("未找到 ripgrep(rg)，glob/grep 退回纯 Java 遍历；装一次 rg 可显著提速。已查找: {}",
                            String.join(", ", ToolDefaults.DEF_SEARCH_RG_CANDIDATES));
            }
            b = bin;
        }
        return b.isEmpty() ? null : b;
    }

    private static String probe() {
        // 测试/降级开关：-Dharness.rg=off 强制走纯 Java 兜底，-Dharness.rg=/path/to/rg 指定二进制。
        String forced = System.getProperty("harness.rg");
        if (forced != null) {
            if ("off".equalsIgnoreCase(forced)) return "";
            if (Files.isExecutable(Path.of(forced))) return forced;
            log.warn("harness.rg={} 不可执行，改走自动探测", forced);
        }
        String env = System.getenv(ToolDefaults.DEF_SEARCH_RG_ENV);
        if (env != null && Files.isExecutable(Path.of(env))) return env;
        String name = isWindows() ? "rg.exe" : "rg";
        String path = System.getenv("PATH");
        if (path != null) {
            // 分隔符按平台取：Windows 是 ';'，硬写 ':' 会让 PATH 探测整段失效
            for (String dir : path.split(File.pathSeparator)) {
                if (dir.isBlank()) continue;
                Path c = Path.of(dir, name);
                if (Files.isRegularFile(c) && Files.isExecutable(c)) return c.toString();
            }
        }
        for (String tpl : ToolDefaults.DEF_SEARCH_RG_CANDIDATES) {
            Path c = RepoPaths.expandHomePath(tpl);   // ~ → user.home，换用户自动跟着走
            if (c != null && Files.isRegularFile(c) && Files.isExecutable(c)) return c.toString();
        }
        return "";
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    private static void killTree(Process p) {
        p.descendants().forEach(ProcessHandle::destroyForcibly);
        p.destroyForcibly();
    }

    /**
     * 在 cwd 里跑 rg，最多取 limit+1 行就收工。
     *
     * @param args rg 参数（不含可执行文件名）
     */
    public static Run run(Ctx ctx, Path cwd, List<String> args, int limit, long timeoutMs) {
        return run(ctx, cwd, args, limit, timeoutMs, null);
    }

    /**
     * @param countable 只有满足它的行才计入 limit。rg --json 每个文件会吐 begin/match/end 三条，
     *                  若按原始行计数，limit=200 实际只拿到 ~67 条命中。
     *                  [OC ripgrep.ts:117-127 先 filter 掉非 match 行再 take(limit+1)]
     */
    public static Run run(Ctx ctx, Path cwd, List<String> args, int limit, long timeoutMs,
                          java.util.function.Predicate<String> countable) {
        String exe = binary();
        List<String> lines = new ArrayList<>();
        if (exe == null) return new Run(lines, false, false, false, false, -1, "ripgrep not available");

        StringBuilder err = new StringBuilder();
        AtomicInteger errBytes = new AtomicInteger();
        Process p = null;
        ScheduledFuture<?> watchdog = null;
        boolean truncated = false;
        boolean cancelled = false;
        boolean timedOut = false;
        // watchdog 是否开火必须显式记账：被 SIGTERM 杀掉后 waitFor 会"成功返回"，
        // 只看退出码会把超时误判成 rg 自身失败（macOS 实测 143）。
        java.util.concurrent.atomic.AtomicBoolean fired = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            List<String> cmd = new ArrayList<>(args.size() + 1);
            cmd.add(exe);
            cmd.addAll(args);
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(cwd.toFile());
            pb.redirectInput(ProcessBuilder.Redirect.from(new File(RepoPaths.nullDevice())));
            p = pb.start();

            // stderr 独立虚拟线程排空（否则管道满会把 rg 阻塞死），只保留前 8KB 用于报错。[OC rg ERROR_BYTES]
            final Process fp = p;
            Thread errReader = Thread.ofVirtual().start(() -> {
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(fp.getErrorStream(), StandardCharsets.UTF_8))) {
                    String l;
                    while ((l = br.readLine()) != null) {
                        if (errBytes.get() < ToolDefaults.DEF_SEARCH_ERR_BYTES) {
                            synchronized (err) {
                                err.append(l).append('\n');
                            }
                            errBytes.addAndGet(l.length() + 1);
                        }
                    }
                } catch (IOException ignore) {
                    /* 进程被杀时流关闭属预期 */
                }
            });

            // 取消必须立刻生效：稀有 pattern 可能一行都不吐，readLine 会一直阻塞，
            // 只在循环里查 isCancelled 等于让停止按钮等满 watchdog（实测 15s）。
            // toolCtx 是每次调用新建的子 Ctx，钩子随调用结束丢弃，不会累积。
            final Process cancelTarget = p;
            if (ctx != null) ctx.onCancel(() -> killTree(cancelTarget));

            // watchdog 只负责"长时间一行都不吐"的病态情况；正常路径靠下面 break+kill 提前收工。
            final Process killed = p;
            watchdog = WATCHDOG.schedule(() -> {
                fired.set(true);
                killTree(killed);
            }, timeoutMs, TimeUnit.MILLISECONDS);

            int counted = 0;
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.isEmpty()) continue;
                    lines.add(line);
                    if (countable != null && !countable.test(line)) continue;   // begin/end/summary 不占额度
                    if (++counted > limit) {   // 多取 1 条只为判定 truncated
                        truncated = true;
                        break;
                    }
                    if (ctx != null && ctx.isCancelled()) {
                        cancelled = true;
                        break;
                    }
                }
            } catch (IOException ignore) {
                /* watchdog/取消/提前销毁导致的中断，按已收集结果返回 */
            }

            if (ctx != null && ctx.isCancelled()) {
                killTree(p);
                return new Run(lines, false, false, true, false, -1, "");
            }
            if (truncated) {          // 够数了：不等退出码，直接杀（对齐 OC rg.ts:130-131）
                // 丢掉最后一条"计数行"，但它后面可能还跟着 end 记录，一并清掉非计数尾巴
                while (!lines.isEmpty() && countable != null && !countable.test(lines.get(lines.size() - 1))) {
                    lines.remove(lines.size() - 1);
                }
                if (!lines.isEmpty()) lines.remove(lines.size() - 1);
                killTree(p);
                return new Run(lines, true, false, cancelled, false, -1, "");
            }
            if (cancelled) {
                killTree(p);
                return new Run(lines, false, false, true, false, -1, "");
            }
            if (!p.waitFor(ToolDefaults.DEF_SEARCH_EXIT_WAIT_MS, TimeUnit.MILLISECONDS)) {
                timedOut = true;
                killTree(p);
            }
            errReader.join(ToolDefaults.DEF_SEARCH_READER_JOIN_MS);
            int code;
            try {
                code = p.exitValue();
            } catch (IllegalStateException e) {
                code = -1;
            }
            String stderr;
            synchronized (err) {
                stderr = err.toString().trim();
            }
            if (timedOut || fired.get()) return new Run(lines, false, true, false, true, code, stderr);
            // rg 约定：0=有命中 1=无命中 2=有错误（可能是部分文件不可读，也可能是正则非法）
            return new Run(lines, false, false, false, code == 2, code, stderr);
        } catch (IOException e) {
            return new Run(lines, false, false, false, false, -1, "ripgrep 启动失败: " + e.getMessage());
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            if (p != null) killTree(p);
            return new Run(lines, false, false, true, false, -1, "interrupted");
        } finally {
            if (watchdog != null) watchdog.cancel(false);
            if (p != null && p.isAlive()) killTree(p);
        }
    }

    /** 是否命中 rg 的"正则语法错误"输出。[OC ripgrep.ts:89-90] */
    public static boolean isInvalidPattern(String stderr) {
        if (stderr == null) return false;
        String t = stderr.toLowerCase();
        return t.contains("regex parse error") || t.contains("error parsing regex");
    }
}
