package dev.harnessj.probe.agent;

import dev.harnessj.probe.ProbeDefaults;

import java.lang.instrument.Instrumentation;

/**
 * 探针入口（{@code -javaagent} 预主）。
 *
 * <p>架构位置：{@code d-impl} 层的可摘除实现（CR-11）。它不参与业务装配、不 import 任何核心类型、
 * <b>不做字节码转换</b>——manifest 里没有 {@code Can-Retransform-Classes}，因为一旦开始改别人的字节码，
 * 「摘掉即降级」就不成立了。所有能力都靠 JDK 自己的只读接口（MXBean、{@code /dev/fd}、JFR 参数回读）。
 *
 * <p>启动顺序讲究：预主跑在 {@code Main.main()} 之前，因此
 * <ol>
 *   <li>此时 {@code RunLog.install()} 还没替换 {@code System.err}，绝不能在这里调日志门面
 *       （会把全进程日志从会话文件里摘走）→ 自述走 {@link ProbeLog} 自己的文件；</li>
 *   <li>未捕获异常处理器要在任何业务线程起来之前装好，所以放这里而不是装配层；</li>
 *   <li>任何失败都必须「什么都不做」地退出：探针起不来只是少了观测，不该让 harness 跑不起来。</li>
 * </ol>
 */
public final class ProbeAgent {

    private static volatile boolean installed;

    private ProbeAgent() {
    }

    /**
     * @param agentArgs {@code mode=serve,interval=60,dir=...,switch=off,console=0}；由
     *                  {@code bin/jvm-opts.sh} 按启动模式生成
     */
    public static void premain(String agentArgs, Instrumentation unused) {
        install(agentArgs);
    }

    static void install(String agentArgs) {
        if (installed) return;
        installed = true;
        long startMs = System.currentTimeMillis();
        try {
            ProbeConfig cfg = ProbeConfig.resolve(agentArgs);
            if (!cfg.enabled()) return;
            ProbeLog log = ProbeLog.open(cfg);
            BootReport.write(log, cfg, startMs);
            Ueh.install(log);

            Thread hb = null;
            Heartbeat beat = null;
            if (cfg.intervalSec() > 0) {
                beat = new Heartbeat(cfg, log);
                hb = new Thread(beat, ProbeDefaults.THREAD_NAME);
                hb.setDaemon(true);   // 采样线程绝不能反过来拖住 JVM 退出
                hb.start();
            } else {
                log.info("heartbeat=off（interval=0），仅启动自述与未捕获异常兜底");
                SnapWriter.write(cfg, Vitals.collect(cfg));   // 至少留一份初始体征
            }
            ExitReport.install(log, cfg, hb, beat, startMs);
        } catch (Throwable broken) {
            try {
                System.err.println("[probe] 探针未启用（不影响运行）: "
                        + broken.getClass().getName() + ": " + ProbeLog.brief(broken.getMessage()));
            } catch (Throwable alsoFailed) {
                // 连告警都发不出去：静默退出，主流程优先
            }
        }
    }
}
