package dev.harnessj.log;

import dev.harnessj.log.spi.LogProvider;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 绑定与入口。业务代码只用 {@link #get}：
 *
 * <pre>
 * private static final Log log = Logs.get(Foo.class);
 * </pre>
 *
 * <p>解析顺序（一次解析、双检锁、全程不抛异常）：
 * <ol>
 *   <li>{@code -Dharness.log.provider} / 环境变量 {@code HARNESS_LOG_PROVIDER}：{@code simple} /
 *       {@code none} / 实现类全限定名 / provider id；</li>
 *   <li>classpath 上 {@code META-INF/services} 声明的实现，按 {@link LogProvider#priority()} 降序，
 *       取第一个 {@code initialize()} 不抛的（正常即 {@code harness-log-log4j2}）；</li>
 *   <li>内置 {@link SimpleProvider}。</li>
 * </ol>
 *
 * <p>结果与告警可通过 {@link #describe()} 自检（CLI {@code harness deps} 一并打印），
 * 避免「日志没出来但没人知道为什么」这类最难查的问题。
 */
public final class Logs {

    static final LogProvider NONE = new LogProvider() {
        @Override
        public String id() {
            return "none";
        }

        @Override
        public int priority() {
            return Integer.MIN_VALUE;
        }

        @Override
        public boolean enabled(String logger, Level level) {
            return false;
        }

        @Override
        public void write(String logger, Level level, Map<String, Object> tags, String message, Throwable error) {
        }
    };

    private static final ConcurrentHashMap<String, Log> CACHE = new ConcurrentHashMap<>();
    private static volatile LogProvider provider;
    private static volatile String note = "";

    private Logs() {
    }

    public static Log get(Class<?> owner) {
        return owner == null ? root() : get(owner.getName());
    }

    public static Log get(String name) {
        if (name == null) return root();
        provider();   // 提前触发绑定（含失败告警），logger 内部按需再取
        return CACHE.computeIfAbsent(name, n -> new Log(n, Map.of()));
    }

    /** 命名线（推荐用于跨类的同一条关注点，如 {@code Logs.get("harness.compaction")}）。 */
    public static Log line(String name) {
        return get(name);
    }

    private static Log root() {
        return get("dev.harnessj");
    }

    /** 运行期改级别（CLI {@code --log-level}）。缓存必须重建，否则 logger 里快照的级别不失效。 */
    public static String setLevelSpec(String spec) {
        String desc = Levels.apply(spec);
        CACHE.clear();
        LogProvider p = provider;
        if (p != null) {
            try {
                p.levelsChanged();
            } catch (Throwable ignore) {
            }
        }
        return desc;
    }

    public static String levelSpec() {
        return Levels.get().describe();
    }

    /** 当前绑定的实现 id：{@code log4j2} / {@code simple} / {@code none}。 */
    public static String providerId() {
        return provider().id();
    }

    public static String describe() {
        LogProvider p = provider();
        return "provider=" + p.describe() + ", " + Levels.get().describe() + (note.isEmpty() ? "" : ", note=" + note);
    }

    /** 显式换实现（测试注入用）。会走 {@code initialize()}，失败自动退回内置 simple。 */
    public static synchronized void use(LogProvider p) {
        LogProvider old = provider;
        if (p == null) {          // 回到自动解析（测试复位用）
            provider = null;
            CACHE.clear();
            return;
        }
        if (old == p) return;
        if (old != null && old != NONE && !(old instanceof SimpleProvider)) {
            try {
                old.shutdown();
            } catch (Throwable ignore) {
            }
        }
        provider = init(p, p.id()) ? p : new SimpleProvider();
        CACHE.clear();
    }

    public static void shutdown() {
        LogProvider p = provider;
        if (p == null || p == NONE) return;
        try {
            p.shutdown();
        } catch (Throwable ignore) {
        }
    }

    /** classpath 上所有候选（含内置 simple），供自检与 CLI 展示。 */
    public static List<String> available() {
        List<String> ids = new ArrayList<>();
        ids.add("simple");
        try {
            for (LogProvider p : ServiceLoader.load(LogProvider.class, Logs.class.getClassLoader())) {
                ids.add(p.id());
            }
        } catch (Throwable ignore) {
        }
        return ids;
    }

    /** 当前绑定实现（门面内部与 Log 动态取用）。 */
    public static LogProvider current() {
        return provider();
    }

    private static LogProvider provider() {
        LogProvider p = provider;
        if (p != null) return p;
        synchronized (Logs.class) {
            if (provider != null) return provider;
            provider = resolve();
            return provider;
        }
    }

    private static LogProvider resolve() {
        String want = System.getProperty("harness.log.provider", System.getenv("HARNESS_LOG_PROVIDER"));
        SimpleProvider fallback = new SimpleProvider();
        List<LogProvider> externals = new ArrayList<>();
        try {
            for (LogProvider p : ServiceLoader.load(LogProvider.class, Logs.class.getClassLoader())) {
                if (p != null && !(p instanceof SimpleProvider)) externals.add(p);
            }
        } catch (Throwable t) {
            note = "service load failed: " + t.getClass().getSimpleName() + ": " + t.getMessage();
        }
        externals.sort(Comparator.comparingInt(LogProvider::priority).reversed());

        if (want != null && !want.isBlank()) {
            String w = want.trim();
            if (w.equalsIgnoreCase("none") || w.equalsIgnoreCase("off")) return NONE;
            if (w.equalsIgnoreCase("simple")) return fallback;
            for (LogProvider p : externals) {
                if (p.id().equalsIgnoreCase(w) || p.getClass().getName().equalsIgnoreCase(w)) {
                    if (init(p, w)) return p;
                }
            }
            warn("harness.log.provider=" + w + " 不可用（可选: " + available() + "），回退兜底实现");
        }
        for (LogProvider p : externals) {
            if (init(p, p.id())) return p;
        }
        return fallback;
    }

    private static boolean init(LogProvider p, String label) {
        try {
            p.initialize();
            return true;
        } catch (Throwable t) {
            note = label + " initialize failed: " + t.getClass().getSimpleName() + ": " + t.getMessage();
            warn("provider " + label + " 初始化失败：" + t);
            return false;
        }
    }

    private static void warn(String msg) {
        try {
            System.err.println("[harness-log] " + msg);
        } catch (Throwable ignore) {
        }
    }
}
