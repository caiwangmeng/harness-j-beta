package dev.harnessj.cli;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 依赖门禁（构建期即红，别让「顺手 import 一个三方库」溜过 review）：
 *
 * <ol>
 *   <li>业务代码只允许 JDK + {@code dev.harnessj} + 白名单第三方；
 *       {@code org.apache.logging} 只许出现在 {@code harness-log-log4j2}；</li>
 *   <li>{@code harness-log} 门面必须纯 JDK（它是所有模块的最底层依赖，一旦带实现就分不开了）；</li>
 *   <li>各模块 pom 里的第三方依赖必须无 {@code <version>}（版本唯一真源是 harness-deps）。</li>
 * </ol>
 *
 * <p>新增第三方 = 改 harness-deps 一处 + 在本文件 {@link #THIRD_PARTY} 登记一行，diff 一眼可见。
 */
class DependencyGateTest {

    /** 允许的第三方根包（groupId/artifactId 由 pom 规则单独校验）。 */
    private static final Set<String> THIRD_PARTY = Set.of(
            "com.fasterxml.jackson",   // jackson-bom 2.17.2 → JSON/JSONC
            "org.apache.logging");     // log4j2 2.24.3 → 仅实现模块

    /** JDK 自带但不在 java.* 下的包（httpserver 是 JDK 内部 API，属工程既有事实）。 */
    private static final Set<String> JDK_EXTRA = Set.of("com.sun.net.httpserver", "javax.", "jdk.");

    /** 允许直接 import org.apache.logging 的模块。 */
    private static final String LOG_IMPL_MODULE = "harness-log-log4j2";

    private static final Pattern IMPORT = Pattern.compile("^import\\s+(?:static\\s+)?([\\w.$]+)");

    @Test
    void 业务代码不得绕过日志门面() throws IOException {
        Path root = repoRoot();
        List<String> violations = new ArrayList<>();
        for (Path module : modules(root)) {
            boolean isImpl = LOG_IMPL_MODULE.equals(module.getFileName().toString());
            Path src = module.resolve("src/main/java");
            if (!Files.isDirectory(src)) continue;
            try (Stream<Path> files = Files.walk(src)) {
                for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                    for (String line : Files.readAllLines(f)) {
                        Matcher m = IMPORT.matcher(line.strip());
                        if (!m.find()) continue;
                        String pkg = m.group(1);
                        if (allowed(pkg, isImpl)) continue;
                        violations.add(root.relativize(f) + " → " + pkg);
                    }
                }
            }
        }
        assertTrue(violations.isEmpty(), () -> "越界 import（白名单 " + THIRD_PARTY + "，日志实现例外模块 "
                + LOG_IMPL_MODULE + "）:\n" + String.join("\n", violations));
    }

    @Test
    void 门面模块必须纯JDK() throws IOException {
        Path src = repoRoot().resolve("harness-log/src/main/java");
        List<String> violations = new ArrayList<>();
        try (Stream<Path> files = Files.walk(src)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                for (String line : Files.readAllLines(f)) {
                    Matcher m = IMPORT.matcher(line.strip());
                    if (!m.find()) continue;
                    String pkg = m.group(1);
                    if (pkg.startsWith("java.") || pkg.startsWith("dev.harnessj.log")) continue;
                    violations.add(root().relativize(f) + " → " + pkg);
                }
            }
        }
        assertTrue(violations.isEmpty(), () -> "harness-log 引入了非 JDK 依赖:\n" + String.join("\n", violations));
    }

    @Test
    void 第三方版本只能在harness_deps声明() throws IOException {
        Path root = repoRoot();
        List<String> violations = new ArrayList<>();
        for (Path module : modules(root)) {
            // harness-deps 就是注册表本身，必须允许写版本。
            if ("harness-deps".equals(module.getFileName().toString())) continue;
            Path pom = module.resolve("pom.xml");
            if (!Files.isRegularFile(pom)) continue;
            List<String> lines = Files.readAllLines(pom);
            for (int i = 0; i < lines.size(); i++) {
                String g = lines.get(i).strip();
                if (!g.startsWith("<groupId>") || g.contains("dev.harnessj") || g.contains("org.apache.maven")) {
                    continue;
                }
                String groupId = g.replace("<groupId>", "").replace("</groupId>", "");
                if (!isThirdParty(groupId)) continue;
                // 往后看 3 行：出现 <version> 即绕开了中央注册表。
                for (int j = i + 1; j < Math.min(i + 4, lines.size()); j++) {
                    if (lines.get(j).strip().startsWith("<version>")) {
                        violations.add(module.getFileName() + " pom.xml:" + (j + 1) + " " + groupId + " 写死了版本");
                    }
                }
            }
        }
        assertTrue(violations.isEmpty(), () -> "第三方版本必须交给 harness-deps（BOM）:\n" + String.join("\n", violations));
    }

    private static boolean allowed(String pkg, boolean logImplModule) {
        if (pkg.startsWith("java.") || pkg.startsWith("dev.harnessj.")) return true;
        for (String j : JDK_EXTRA) if (pkg.startsWith(j)) return true;
        if (pkg.startsWith("org.apache.logging")) return logImplModule;
        for (String t : THIRD_PARTY) if (pkg.startsWith(t)) return true;
        return false;
    }

    private static boolean isThirdParty(String groupId) {
        return !groupId.startsWith("dev.harnessj") && !groupId.startsWith("org.junit")
                && !groupId.startsWith("org.apache.maven");
    }

    private static Path root() {
        return repoRoot();
    }

    private static List<Path> modules(Path root) throws IOException {
        try (Stream<Path> s = Files.list(root)) {
            return s.filter(p -> p.getFileName().toString().startsWith("harness-")
                    && Files.isRegularFile(p.resolve("pom.xml"))).sorted(Comparator.comparing(Path::toString)).toList();
        }
    }

    private static Path repoRoot() {
        Path p = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        for (int i = 0; i < 4 && p != null; i++, p = p.getParent()) {
            if (Files.isRegularFile(p.resolve("harness-deps/pom.xml"))) return p;
        }
        throw new IllegalStateException("找不到仓库根（harness-deps/pom.xml），当前 " + System.getProperty("user.dir"));
    }
}
