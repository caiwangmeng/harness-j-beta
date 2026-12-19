package dev.harnessj.probe.agent;

import dev.harnessj.probe.ProbeDefaults;
import dev.harnessj.probe.ProbeRegistry;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 退出遗言（进程级 shutdown hook）。
 *
 * <p>三条硬约束，都来自本工程的既有事实：
 * <ul>
 *   <li><b>必须快</b>：{@code bin/harness-j-stop.sh} 是 {@code kill} → 等 20×0.25s → {@code kill -9}。
 *       收尾超过 {@link ProbeDefaults#DEF_EXIT_GRACE_MS} 就是在给系统添乱，所以每步都用剩余预算把关，
 *       超了直接放弃；</li>
 *   <li><b>不保证跑到</b>：{@code -XX:+ExitOnOutOfMemoryError}（{@code bin/jvm-opts.sh}）是硬退出，
 *       hook 可能压根不执行——正因如此 {@link BootReport} 用「有没有 exit 记录」反推上次死法，
 *       而不是指望这里；</li>
 *   <li><b>不改变退出码</b>：hook 里只写文件，任何异常就地吞掉。</li>
 * </ul>
 */
final class ExitReport {

    private static final DateTimeFormatter WALL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private ExitReport() {
    }

    static void install(ProbeLog log, ProbeConfig cfg, Thread heartbeat, Heartbeat beat, long startMs) {
        Thread hook = new Thread(() -> run(log, cfg, heartbeat, beat, startMs), ProbeDefaults.THREAD_NAME + "-exit");
        try {
            Runtime.getRuntime().addShutdownHook(hook);
        } catch (Throwable cannotHook) {
            //  JVM 已在退出过程中（或 SecurityManager 拦了）：没有遗言也比卡住好
        }
    }

    private static void run(ProbeLog log, ProbeConfig cfg, Thread heartbeat, Heartbeat beat, long startMs) {
        long deadline = System.currentTimeMillis() + ProbeDefaults.DEF_EXIT_GRACE_MS;
        if (heartbeat != null) {
            heartbeat.interrupt();
            try {
                long left = deadline - System.currentTimeMillis();
                if (left > 0) heartbeat.join(left);
            } catch (InterruptedException ignore) {
                Thread.currentThread().interrupt();
            }
        }
        long upSec = (System.currentTimeMillis() - startMs) / 1000L;
        log.info("exit up=" + upSec + "s ticks=" + (beat == null ? 0 : beat.ticks())
                + " alarms=" + (beat == null ? 0 : beat.alarms())
                + " sources=" + ProbeRegistry.size()
                + " reason=shutdown-hook");
        ProbeLog.appendState(cfg.dir(), "exit pid=" + ProbeLog.pid() + " at=" + LocalDateTime.now().format(WALL)
                + " up=" + upSec + "s reason=shutdown-hook");
        shutdownLogBackend();
        log.close();
    }

    /**
     * 收尾日志门面：{@code Logs.shutdown()} 在生产代码里从未被调用，而 {@code harness-log-log4j2-console-file.xml}
     * 开了 {@code bufferedIO} —— 不关就可能丢掉尾部日志。
     *
     * <p>用反射而不是 compile 依赖 {@code harness-log}：agent jar 里若打进一份门面类，
     * 就与核心 fat jar 里的那份形成同名双副本（同名同类虽不致出错，但等于给自己埋遮蔽的雷）；
     * 探针可摘除的代价就是这个调用可有可无。
     */
    private static void shutdownLogBackend() {
        try {
            Class<?> logs = Class.forName("dev.harnessj.log.Logs");
            logs.getMethod("shutdown").invoke(null);
        } catch (Throwable absentOrBroken) {
            // 门面不在 classpath 或已关过：忽略
        }
    }
}
