package dev.harnessj.probe.agent;

import java.util.Map;

/**
 * 独立自检入口：{@code java -jar harness-probe-agent.jar [mode=serve]}。
 *
 * <p>用途很窄但必要——它验证的是「探针这套读数在本机 JDK 上是否拿得到」，而不是被测进程本身
 * （自己的 JVM 刚起步，堆只有几十 MB）。CI/离线环境下用它代替 {@code mvn test}（本机 surefire
 * provider 拉不到时的既有做法，见 {@code tools-verify/Check.java}），
 * 任一关键字段拿不到就 exit 1，不会被当成「输出为空也算过」。
 */
public final class ProbeMain {

    public static void main(String[] args) {
        String agentArgs = String.join(",", args);
        ProbeConfig cfg = ProbeConfig.resolve(agentArgs.isBlank() ? "mode=cli,interval=0" : agentArgs);
        Map<String, Object> v = Vitals.collect(cfg);
        System.out.println("harness-probe 自检 profile=" + cfg.profile() + " pid=" + ProbeLog.pid());
        System.out.println("  " + Heartbeat.line(v));
        System.out.println("  jfr=" + v.get("jfr") + " crashFiles=" + v.get("crashFiles")
                + " jvmArgs=" + String.valueOf(v.get("jvmArgs")).length() + "字符");
        String[] required = {"heapUsed", "heapMax", "metaUsed", "threads", "gcYoungCount", "fdCount", "uptimeSec"};
        for (String k : required) {
            Object val = v.get(k);
            if (val == null) {
                System.err.println("FAIL 缺字段 " + k + "（该平台/该 JDK 取不到，需改采样口径）");
                System.exit(1);
            }
        }
        if (Long.parseLong(String.valueOf(v.get("heapMax"))) <= 0) {
            System.err.println("FAIL heapMax<=0：无上限的 JVM 上 ratio 判定应跳过（见 Alarm），实际=" + v.get("heapMax"));
        }
        System.out.println("PASS 字段齐全");
    }
}
