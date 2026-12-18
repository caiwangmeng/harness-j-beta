package dev.harnessj.probe.agent;

import dev.harnessj.probe.ProbeDefaults;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 探针配置（三级：agent 参数 &gt; 系统属性 &gt; 环境变量 &gt; {@link ProbeDefaults}）。
 *
 * <p>为什么优先 agent 参数：{@code bin/jvm-opts.sh} 已经知道本次是 serve 还是 cli
 * （{@code harness_jvm_opts serve|cli}），直接以 {@code -javaagent:xxx.jar=mode=serve} 传进来最准，
 * 不必让探针去猜命令行。属性/环境变量留给人工排障时临时覆盖。
 */
record ProbeConfig(String profile, String switchMode, int intervalSec, Path dir, long fdMax, boolean console) {

    /** agent 参数串（{@code mode=serve,interval=0,dir=...}）解析出的配置；{@link #enabled()} 为 false 表示什么都不做。 */
    static ProbeConfig resolve(String agentArgs) {
        Map<String, String> a = parseArgs(agentArgs);
        String profile = pick(a, "mode", ProbeDefaults.PROP_MODE + ".profile", null,
                detectProfile());
        String sw = pick(a, "switch", ProbeDefaults.PROP_MODE, ProbeDefaults.ENV_MODE, ProbeDefaults.DEF_MODE);
        sw = sw.toLowerCase();

        int defInterval = "serve".equals(profile)
                ? ProbeDefaults.DEF_INTERVAL_SERVE_SEC : ProbeDefaults.DEF_INTERVAL_CLI_SEC;
        int interval = intPick(a, "interval", ProbeDefaults.PROP_INTERVAL, ProbeDefaults.ENV_INTERVAL, defInterval);

        String dirEnv = orElse(System.getenv(ProbeDefaults.ENV_DIR), System.getenv("HARNESS_LOG_DIR"));
        Path dir = Path.of(pick(a, "dir", ProbeDefaults.PROP_DIR, null,
                expandHome(orElse(dirEnv, System.getProperty("user.home") + "/.harness/logs"))));

        long fdMax = longPick(a, "fdmax", "harness.probe.fdmax", "HARNESS_FD_MAX", 0L);
        boolean console = !"0".equals(pick(a, "console", "harness.probe.console", "HARNESS_PROBE_CONSOLE", "1"));
        return new ProbeConfig(profile, sw, Math.max(0, interval), dir, fdMax, console);
    }

    /** {@code off} 全关；{@code serve}（默认）只挂常驻进程；{@code on} 含一次性命令。 */
    boolean enabled() {
        return !ProbeDefaults.MODE_OFF.equals(switchMode) && !ProbeDefaults.MODE_OFF.equals(profile)
                && !(ProbeDefaults.MODE_SERVE.equals(switchMode) && !"serve".equals(profile));
    }

    boolean serve() {
        return "serve".equals(profile);
    }

    /**
     * 命令行兜底：{@code -javaagent} 没带 mode 时，从 {@code sun.java.command} 里认 serve 子命令
     * （形如 {@code .../harness-cli-0.1.0-SNAPSHOT.jar serve 48080}）。认不出来按 cli 档处理——
     * 宁可少观测，也不要给一次性命令塞周期线程。
     */
    private static String detectProfile() {
        String cmd = System.getProperty("sun.java.command", "");
        for (String tok : cmd.split("\\s+")) {
            if (tok.equals("serve")) return "serve";
            if (!tok.startsWith("-")) break;   // 第一个非 JVM 样的参数就是子命令位
        }
        return "cli";
    }

    private static Map<String, String> parseArgs(String s) {
        Map<String, String> out = new LinkedHashMap<>();
        if (s == null || s.isBlank()) return out;
        for (String kv : s.split(",")) {
            int i = kv.indexOf('=');
            if (i <= 0) {
                if (!kv.isBlank()) out.put(kv.trim(), "1");
                continue;
            }
            out.put(kv.substring(0, i).trim(), kv.substring(i + 1).trim());
        }
        return out;
    }

    private static String pick(Map<String, String> a, String arg, String prop, String env, String def) {
        String v = a.get(arg);
        if (v != null && !v.isBlank()) return v;
        v = System.getProperty(prop);
        if (v != null && !v.isBlank()) return v;
        if (env != null) {
            v = System.getenv(env);
            if (v != null && !v.isBlank()) return v;
        }
        return def == null ? "" : def;
    }

    private static int intPick(Map<String, String> a, String arg, String prop, String env, int def) {
        String v = pick(a, arg, prop, env, null);
        if (v == null || v.isBlank()) return def;
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException bad) {
            return def;   // 配错就回落默认：探针不得因为一个数字让整个进程起不来
        }
    }

    private static long longPick(Map<String, String> a, String arg, String prop, String env, long def) {
        String v = pick(a, arg, prop, env, null);
        if (v == null || v.isBlank()) return def;
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException bad) {
            return def;
        }
    }

    private static String orElse(String v, String fallback) {
        return v == null || v.isBlank() ? fallback : v;
    }

    /** 与门面一致：支持以 ~ 开头的路径（HARNESS_LOG_DIR 常被写成 ~/...）。 */
    private static String expandHome(String p) {
        if (p.startsWith("~/") || p.equals("~")) {
            return System.getProperty("user.home") + p.substring(1);
        }
        return p;
    }

    /** 供横幅回显：一眼看清「这次到底按什么配置在跑」。 */
    String describe() {
        return "profile=" + profile + " switch=" + switchMode + " interval=" + intervalSec + "s dir=" + dir
                + (fdMax > 0 ? " fdmax=" + fdMax : " fdmax=?");
    }
}
