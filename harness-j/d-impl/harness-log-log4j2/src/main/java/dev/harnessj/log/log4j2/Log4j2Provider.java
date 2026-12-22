package dev.harnessj.log.log4j2;

import dev.harnessj.log.Level;
import dev.harnessj.log.Levels;
import dev.harnessj.log.LogFmt;
import dev.harnessj.log.spi.LogProvider;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.config.ConfigurationSource;

import java.io.File;
import java.io.InputStream;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Apache Log4j2 实现（本工程唯一 import {@code org.apache.logging} 的模块，越界由
 * {@code DependencyGateTest} 拦断）。
 *
 * <p>配置来源，从高到低：
 * <ol>
 *   <li>{@code -Dlog4j2.configurationFile} / 环境变量 {@code HARNESS_LOG_CONFIG}
 *       —— 路径或 URL 交 log4j2 自己解析，本类不改写；</li>
 *   <li>jar 内置 XML（{@code harness-log4j2-console.xml} / {@code -console-file.xml}）。
 *       <b>刻意不占用 {@code log4j2.xml} 这个名字</b>：harness 既是 CLI 也是库，抢全局配置名
 *       会污染宿主应用。</li>
 * </ol>
 *
 * <p>root 级别在装载后按门面 {@link Levels#minimum()} 覆写，让 {@code HARNESS_LOG} 成为
 * 级别唯一真源；自带 xml 时不覆写（完全按用户的配置走）。
 *
 * <p>版本 2.24.3：只用 log4j-api + log4j-core，Java 8 字节码、JDK 21/24 实测通过、无已知 CVE。
 * 不引 log4j-1.2-api/taglib/jcl 等外围包，也启用 {@code formatMsgNoLookups} 关掉消息内插值解析。
 *
 * <p>虚拟线程注意：默认<b>不写 ThreadContext（MDC）</b>——EventBus 用虚拟线程派发，MDC 既会跨线程丢、
 * 又给每个虚拟线程挂一份 map。维度一律渲染进消息；确有需要（例如自定义 pattern 用 {@code %X{session}}）
 * 再 {@code -Dharness.log4j2.mdc=true}，那条路径会在写完即摘。
 */
public final class Log4j2Provider implements LogProvider {

    /** 滚动文件路径；置为 {@code off} 只走控制台。 */
    static final String PROP_FILE = "harness.log.file";
    static final String PROP_MDC = "harness.log4j2.mdc";
    private static final String RES_CONSOLE = "/harness-log4j2-console.xml";
    private static final String RES_CONSOLE_FILE = "/harness-log4j2-console-file.xml";
    private static final String DEF_PATTERN = "%d{yyyy-MM-dd HH:mm:ss.SSS} %-5level [%t] %c{1.} - %msg%n";

    private final Map<String, org.apache.logging.log4j.Logger> loggers = new ConcurrentHashMap<>();
    private volatile String describe = "log4j2";

    @Override
    public String id() {
        return "log4j2";
    }

    @Override
    public int priority() {
        return 100;
    }

    @Override
    public String describe() {
        return describe;
    }

    @Override
    public void initialize() {
        // 这些开关必须在 log4j-core 首次读取配置之前落定，故顺序敏感。
        setIfAbsent("log4j2.disable.jmx", "true");        // 不起 MBean（省端口与类加载噪声）
        // 关掉 log4j2 自带的 shutdownHook，日志后端的关闭时机交给工程的收尾序列（Logs.shutdown()）。
        // 实测原因：core 自己那个 hook 与我们的收尾 hook 是<b>并发启动</b>的、先后不可控；
        // 它抢先 stop 掉 LoggerContext 之后，"wal_checkpoint 搬了几帧""flush 每步 status"
        // 这些退出留痕会整段消失 —— 而那恰恰是停服之后唯一要看的东西（现象：库里有 process_exit
        // 事件行，但日志文件里查不到任何 flush 记录，像没做收尾）。
        // 关掉后顺序变成确定的：RunLog 的 hook → flush 各步（此时日志仍在写）→ log-backend 落盘。
        // 用户显式 -Dlog4j2.shutdownHookEnabled=true 的意图优先（setIfAbsent 不覆盖）。
        setIfAbsent("log4j2.shutdownHookEnabled", "false");
        setIfAbsent("log4j2.formatMsgNoLookups", "true"); // 日志文本里的 ${...} 不做插值（含 jndi）
        setIfAbsent("log4j2.is.webapp", "false");

        String user = System.getProperty("log4j2.configurationFile", System.getenv("HARNESS_LOG_CONFIG"));
        boolean builtin = user == null || user.isBlank();
        String location = null;
        if (!builtin) {
            location = toLocation(user.trim());
            describe = "log4j2(user=" + user.trim() + ")";
        } else {
            // 先把内置配置位置写进 log4j2.configurationFile，再首次触发 context：
            // 若改用 Configurator.initialize(source)，core 会先用「找不到配置」的默认配置起一次，
            // 白打一条 WARN——日志系统自己制造噪声最难看（fat jar 里资源是 jar:file:...!/xxx.xml，core 支持）。
            String res = file() != null ? RES_CONSOLE_FILE : RES_CONSOLE;
            location = bundledLocation(res);
            describe = "log4j2@" + apiVersion() + (location != null ? " builtin=" + location : " builtin=stream")
                    + (file() == null ? " console" : " console+file(" + file() + ")");
        }
        String wantName = builtin ? (file() != null ? "harness-file" : "harness") : null;
        if (location != null) System.setProperty("log4j2.configurationFile", location);
        else if (builtin) {
            try (InputStream in = Log4j2Provider.class.getResourceAsStream(
                    file() != null ? RES_CONSOLE_FILE : RES_CONSOLE)) {
                if (in == null) throw new IllegalStateException("内置日志配置缺失");
                Configurator.initialize(Log4j2Provider.class.getClassLoader(), new ConfigurationSource(in));
            } catch (Exception e) {
                throw new IllegalStateException("log4j2 内置配置装载失败: " + e, e);
            }
        }
        LogManager.getLogger("dev.harnessj.log.probe");   // 首次装载（按上面的属性位置）
        if (location != null) {
            Object ctx = LogManager.getContext(false);
            if (ctx instanceof LoggerContext lc && lc.getConfiguration() != null
                    && (wantName == null || !wantName.equals(lc.getConfiguration().getName()))) {
                Configurator.reconfigure(URI.create(location));   // 同进程二次绑定（测试/换配置）必须重载
            }
        }
        if (builtin) syncRootLevel();                     // 用户自带 xml 时不改他的级别
        else loggers.clear();
        describe = describe + " root=" + Levels.get().minimum();
    }

    /** 用户给的配置文件转成 log4j2 可解析的位置（裸路径补 file:，classpath: 原样）。 */
    private static String toLocation(String s) {
        if (s.contains(":")) return s;
        return new File(s).toURI().toString();
    }

    /** jar 内资源的绝对位置：fat jar 得到 {@code jar:file:...!/xxx.xml}，开发期得到 {@code file:...}。 */
    private static String bundledLocation(String resource) {
        try {
            var url = Log4j2Provider.class.getResource(resource);
            return url == null ? null : url.toExternalForm();
        } catch (Throwable t) {
            return null;
        }
    }

    /** 版本号自检：普通 jar 走 package，fat jar 走 maven 元数据，都没有则 unknown。 */
    private static String apiVersion() {
        try {
            String v = org.apache.logging.log4j.Level.class.getPackage().getImplementationVersion();
            if (v != null && !v.isBlank()) return v;
        } catch (Throwable ignore) {
        }
        try (InputStream in = Log4j2Provider.class.getResourceAsStream(
                "/META-INF/maven/org.apache.logging.log4j/log4j-core/pom.properties")) {
            if (in != null) {
                java.util.Properties p = new java.util.Properties();
                p.load(in);
                String v = p.getProperty("version");
                if (v != null && !v.isBlank()) return v;
            }
        } catch (Throwable ignore) {
        }
        return "unknown";
    }

    /**
     * 门面级别变了（CLI {@code --log-level} / 运行期 {@link Logs#setLevelSpec}）→ 把 root 级别同步过去。
     * 不同步会出现「门面放行、log4j2 卡在 INFO 静默丢弃」这种最难查的错位。
     */
    @Override
    public void levelsChanged() {
        syncRootLevel();
        loggers.clear();
    }

    private void syncRootLevel() {
        Object ctx = LogManager.getContext(false);
        if (ctx instanceof LoggerContext lc && lc.getConfiguration() != null) {
            lc.getConfiguration().getRootLogger().setLevel(map(Levels.get().minimum()));
        }
        loggers.clear();
    }

    @Override
    public void shutdown() {
        loggers.clear();
        try {
            Object ctx = LogManager.getContext(false);
            if (ctx instanceof LoggerContext lc) lc.stop();
        } catch (Throwable ignore) {
        }
    }

    @Override
    public boolean enabled(String logger, Level level) {
        if (level == Level.OFF) return false;
        org.apache.logging.log4j.Logger l = log(logger);
        return l != null && l.isEnabled(map(level));
    }

    @Override
    public void write(String logger, Level level, Map<String, Object> tags, String message, Throwable error) {
        org.apache.logging.log4j.Logger l = log(logger);
        org.apache.logging.log4j.Level lv = map(level);
        if (l == null || !l.isEnabled(lv)) return;
        boolean mdc = Boolean.parseBoolean(System.getProperty(PROP_MDC, "false"));
        StringBuilder sb = new StringBuilder(message.length() + 32);
        sb.append(message);
        if (!mdc) LogFmt.appendTags(sb, tags);
        if (!mdc || tags.isEmpty()) {
            l.log(lv, sb.toString(), error);
            return;
        }
        Map<String, String> put = new LinkedHashMap<>();
        tags.forEach((k, v) -> put.put(k, String.valueOf(v)));
        try {
            org.apache.logging.log4j.ThreadContext.putAll(put);
            l.log(lv, sb.toString(), error);
        } finally {
            put.keySet().forEach(org.apache.logging.log4j.ThreadContext::remove);
        }
    }

    private org.apache.logging.log4j.Logger log(String name) {
        try {
            return loggers.computeIfAbsent(name, LogManager::getLogger);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * {@code -Dharness.log.file} → {@code $HARNESS_LOG_TARGET} → 解析不出就是 {@code null}。
     *
     * <p><b>没有默认路径</b>：返回 null 时 {@code initialize()} 走 console-only 配置，
     * RollingFile 整个不装载。别指望"什么都不配也会落文件"——实测这样静默过很久。
     *
     * <p>环境变量名是 {@code HARNESS_LOG_TARGET}，<b>不是</b> {@code HARNESS_LOG_FILE}：后者是
     * bin/harness-j.sh 里 shell 重定向的落点，两者同名会让人以为开了文件日志而实际没开。
     */
    private static String file() {
        String f = first(System.getProperty(PROP_FILE), System.getenv("HARNESS_LOG_TARGET"));
        if (f == null || f.isBlank() || f.equalsIgnoreCase("off") || f.equalsIgnoreCase("none")) return null;
        if (f != null && f.startsWith("~")) f = System.getProperty("user.home") + f.substring(1);
        return f;
    }

    private static String first(String a, String b) {
        return a != null ? a : b;
    }

    private static org.apache.logging.log4j.Level map(Level level) {
        return switch (level) {
            case OFF -> org.apache.logging.log4j.Level.OFF;
            case ERROR -> org.apache.logging.log4j.Level.ERROR;
            case WARN -> org.apache.logging.log4j.Level.WARN;
            case INFO -> org.apache.logging.log4j.Level.INFO;
            case DEBUG -> org.apache.logging.log4j.Level.DEBUG;
            case TRACE -> org.apache.logging.log4j.Level.TRACE;
        };
    }

    private static void setIfAbsent(String key, String value) {
        if (System.getProperty(key) == null || System.getProperty(key).isBlank()) System.setProperty(key, value);
    }
}
