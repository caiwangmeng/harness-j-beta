package dev.harnessj.cli;

import dev.harnessj.log.Logs;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code harness deps}：把「除 JDK 外到底引了什么」变成一条可执行命令。
 *
 * <p>三层来源，可信度从高到低：
 * <ol>
 *   <li>{@code META-INF/harness/third-party.txt}——打包期由 maven-dependency-plugin 落进 jar 的
 *       解析结果（含传递依赖）；</li>
 *   <li>已加载类的 CodeSource（无清单时的降级视图，只能看到此刻真正用过的 jar）；</li>
 *   <li>本类的用途注解表 {@link #USAGE}（人写的说明，与 harness-deps/pom.xml 对应）。</li>
 * </ol>
 * 另外打印日志实现绑定情况，避免「日志没输出但没人知道为什么」。
 */
public final class DepsCommand {

    private static final String MANIFEST = "/META-INF/harness/third-party.txt";

    /** groupId 前缀 → 用途 + 使用模块（与 harness-deps 的注释保持一致）。 */
    private static final Map<String, String> USAGE = new LinkedHashMap<>();

    static {
        USAGE.put("com.fasterxml.jackson", "JSON/JSONC 编解码 → schema,llm,tool,store,observability,eval,multi-input,cli");
        USAGE.put("org.apache.logging.log4j", "日志实现（仅 harness-log-log4j2 可见，业务走门面）");
        USAGE.put("org.xerial", "SQLite JDBC 驱动 → harness-store（会话/事件/任务表）");
        USAGE.put("org.slf4j", "slf4j-api：sqlite-jdbc 的传递依赖，由 log4j-slf4j2-impl 收编，业务不得直接用");
        USAGE.put("org.junit", "测试期依赖，不进产物");
    }

    private DepsCommand() {
    }

    public static void main(String[] args) throws Exception {
        System.out.println("harness-j 第三方依赖清单（除 JDK 外）");
        System.out.println("─".repeat(72));
        List<String> listed = fromManifest();
        if (listed.isEmpty()) {
            System.out.println("(缺 " + MANIFEST + "，降级为已加载类探测；正式产物请走 mvn package)");
            listed = fromLoadedClasses();
        }
        if (listed.isEmpty()) {
            System.out.println("（无：当前进程未加载任何第三方类）");
        }
        for (String a : listed) {
            System.out.printf("  %-52s %s%n", a, usageOf(a));
        }
        System.out.println("─".repeat(72));
        System.out.println("  外部可执行依赖: git（harness-snapshot 影子仓库，ProcessBuilder 调用，非 jar）");
        System.out.println("  JDK 内置（无需 jar）: java.net.http.HttpClient → llm 两个 provider/tool WebFetch/multi-input QwenAsr;");
        System.out.println("                          com.sun.net.httpserver → cli serve; java.sql → store");
        System.out.println("  版本唯一真源: harness-deps/pom.xml；越界引入由 DependencyGateTest 拦断");
        System.out.println("─".repeat(72));
        System.out.println("  日志: " + Logs.describe());
        System.out.println("        候选实现: " + Logs.available()
                + "（选择：-Dharness.log.provider=simple|none|<id>，级别：HARNESS_LOG 或 --log-level）");
        System.out.println("        文件输出（默认关，CLI 由 RunLog 兜）: -Dharness.log.file=~/.harness-j/harness.log");
    }

    /** 打包期清单。dependency:list 的行形如 {@code    org.xerial:sqlite-jdbc:jar:3.45.3.0:compile}。 */
    private static List<String> fromManifest() {
        List<String> out = new ArrayList<>();
        try (InputStream in = DepsCommand.class.getResourceAsStream(MANIFEST)) {
            if (in == null) return out;
            BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = r.readLine()) != null) {
                String s = line.trim();
                if (s.endsWith(".jar") || s.contains("harness-")) continue;
                String[] parts = s.split(":");
                if (parts.length < 4 || s.startsWith("dev.harnessj") || s.startsWith("Transitive")) continue;
                if (!parts[2].equals("jar")) continue;
                out.add(parts[0] + ":" + parts[1] + ":" + parts[3]);
            }
        } catch (IOException ignore) {
        }
        return out;
    }

    /** 降级视图：从已加载类的 CodeSource 反推（IDE 里跑时没有打包清单也能看清用了什么）。 */
    private static List<String> fromLoadedClasses() {
        Map<String, String> seen = new LinkedHashMap<>();
        for (String pkg : List.of("com.fasterxml.jackson.databind", "com.fasterxml.jackson.core",
                "com.fasterxml.jackson.annotation", "org.apache.logging.log4j", "org.sqlite")) {
            try {
                Package p = Package.getPackage(pkg);
                if (p == null || p.getImplementationVersion() == null) continue;
                seen.put(pkg, pkg + ":" + p.getImplementationVersion());
            } catch (Throwable ignore) {
            }
        }
        return new ArrayList<>(seen.values());
    }

    private static String usageOf(String artifact) {
        for (var e : USAGE.entrySet()) {
            if (artifact.startsWith(e.getKey())) return e.getValue();
        }
        return "";
    }
}
