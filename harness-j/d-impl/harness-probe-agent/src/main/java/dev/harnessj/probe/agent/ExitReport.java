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
 *   <li><b>不与核心的落库收尾抢日志</b>：核心装配时置 {@code harness.log.owner=core}
 *       （键名见 {@link ProbeDefaults#PROP_LOG_OWNER}），探针看到就让路不再关后端。
 *       不这么做的话 hook 并发会把 flush 的留痕整段带走 —— 实测症状是"库里有退出记录、
 *       日志里查不到任何收尾行"，像没做收尾。</li>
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
                + " up=" + upSec + "s reason=shutdown-hook" + logHandoffSuffix());
        // 交权时不再关日志后端（见 ProbeDefaults.PROP_LOG_OWNER 的说明）：核心会把 flush 序列
        // 跑完（含 wal_checkpoint 的留痕），最后一步自己调 Logs.shutdown()。
        if (!logsHandedOff()) shutdownLogBackend();
        log.close();
    }

    /** 日志后端是否已交给核心收尾（探针据此让路）。读不到属性/值为空都按"没交"处理。 */
    private static boolean logsHandedOff() {
        try {
            return ProbeDefaults.LOG_OWNER_CORE.equalsIgnoreCase(
                    System.getProperty(ProbeDefaults.PROP_LOG_OWNER, "").trim());
        } catch (Throwable forbidden) {
            // SecurityManager 之类读不到属性：按原行为自己关，宁可重复关也不能不关（bufferedIO 会丢尾部）。
            return false;
        }
    }

    /** state 行里带上让路事实，事后能从 probe-&lt;pid&gt;.log 直接看出"是谁关的日志"。 */
    private static String logHandoffSuffix() {
        return logsHandedOff() ? " logOwner=core" : "";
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
