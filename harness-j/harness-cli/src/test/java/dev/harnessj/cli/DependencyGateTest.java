package dev.harnessj.cli;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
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
 *   <li>{@code d-interface/} 整层必须纯 JDK（契约一旦带实现就分不开了）；</li>
 *   <li>核心模块不得 import {@code d-impl/} 里的类型——实现只能靠 services / -javaagent / 系统属性激活；</li>
 *   <li>各模块 pom 里的第三方依赖必须无 {@code <version>}（版本唯一真源是 harness-deps）；</li>
 *   <li>模块发现范围本身也要断言：目录重构后若漏扫某一层，宁可红，不能静默放行（CR-11.2）。</li>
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

    /**
     * 「实现层模块 → 该模块独享的第三方包」例外（CR-11.2 的延伸）。
     *
     * <p>飞书 SDK（com.lark.*）只准出现在 d-impl/harness-im-feishu 里——它本身就是为"可摘除"
     * 而生的外挂实现：jar 不在 classpath 时核心模块照常运行，所以它的第三方面不必进全局
     * {@link #THIRD_PARTY}（进了就等于承认任何模块都能 import 飞书）。
     *
     * <p>刻意不给 harness-log-log4j2 也套用本表：那条是历史既有事实（且 log4j2 有全局
     * THIRD_PARTY 条目打底），改它只会扩大本次 diff 面。
     */
    private static final Map<String, String> IMPL_ONLY_THIRD_PARTY = Map.of(
            "harness-im-feishu", "com.lark.");

    /** 契约层目录（CR-11）：只放纯接口/门面，零第三方。 */
    private static final String IFACE_LAYER = "d-interface";

    /** 实现层目录（CR-11）：可摘除实现，核心代码不得 import。 */
    private static final String IMPL_LAYER = "d-impl";

    /** 模块发现必须覆盖到的模块。漏了说明目录又动了而本文件没跟着改——静默漏检比报错更危险。 */
    private static final Set<String> MUST_SCAN = Set.of("harness-log", "harness-log-log4j2", "harness-engine", "harness-cli");

    private static final Pattern IMPORT = Pattern.compile("^import\\s+(?:static\\s+)?([\\w.$]+)");

    @Test
    void 业务代码不得绕过日志门面() throws IOException {
        Path root = repoRoot();
        List<String> violations = new ArrayList<>();
        for (Path module : modules(root)) {
            String moduleName = module.getFileName().toString();
            boolean isImpl = LOG_IMPL_MODULE.equals(moduleName);
            for (Path f : javaFiles(module.resolve("src/main/java"))) {
                for (String pkg : importsOf(f)) {
                    if (allowed(pkg, isImpl, moduleName)) continue;
                    violations.add(root.relativize(f) + " → " + pkg);
                }
            }
        }
        assertTrue(violations.isEmpty(), () -> "越界 import（白名单 " + THIRD_PARTY + "，实现层独享 "
                + IMPL_ONLY_THIRD_PARTY + "）:\n" + String.join("\n", violations));
    }

    @Test
    void 门面模块必须纯JDK() throws IOException {
        Path src = moduleDir("harness-log").resolve("src/main/java");
        List<String> violations = new ArrayList<>();
        for (Path f : javaFiles(src)) {
            for (String pkg : importsOf(f)) {
                if (pkg.startsWith("java.") || pkg.startsWith("dev.harnessj.log")) continue;
                violations.add(root().relativize(f) + " → " + pkg);
            }
        }
        assertTrue(violations.isEmpty(), () -> "harness-log 引入了非 JDK 依赖:\n" + String.join("\n", violations));
    }

    @Test
    void 契约层只能依赖JDK与本层() throws IOException {
        Path root = repoRoot();
        Set<String> implPkgs = layerPackages(root, IMPL_LAYER);
        Set<String> apiPkgs = layerPackages(root, IFACE_LAYER);
        List<String> violations = new ArrayList<>();
        for (Path module : modules(root)) {
            if (!IFACE_LAYER.equals(layerOf(module))) continue;
            for (Path f : javaFiles(module.resolve("src/main/java"))) {
                for (String pkg : importsOf(f)) {
                    if (pkg.startsWith("java.")) continue;
                    boolean inLayer = false;
                    for (String ap : apiPkgs) {
                        if (pkg.equals(ap) || pkg.startsWith(ap + ".")) {
                            inLayer = true;
                            break;
                        }
                    }
                    if (!inLayer) {
                        violations.add(root.relativize(f) + " → " + pkg + "（契约层只许 java.* 与 "
                                + IFACE_LAYER + " 内部包；核心类型或第三方都不许）");
                        continue;
                    }
                    for (String ip : implPkgs) {
                        if (pkg.equals(ip) || pkg.startsWith(ip + ".")) {
                            violations.add(root.relativize(f) + " → " + pkg + "（契约反向依赖实现）");
                            break;
                        }
                    }
                }
            }
        }
        assertTrue(violations.isEmpty(), () -> IFACE_LAYER + " 不再是纯契约层:\n" + String.join("\n", violations));
    }

    @Test
    void 核心代码不得依赖实现层() throws IOException {
        Path root = repoRoot();
        Set<String> implPkgs = layerPackages(root, IMPL_LAYER);
        List<String> violations = new ArrayList<>();
        for (Path module : modules(root)) {
            String layer = layerOf(module);
            // 实现层内部自便；契约层由上一条管。
            if (IMPL_LAYER.equals(layer) || IFACE_LAYER.equals(layer)) continue;
            for (Path f : javaFiles(module.resolve("src/main/java"))) {
                for (String pkg : importsOf(f)) {
                    for (String ip : implPkgs) {
                        if (pkg.equals(ip) || pkg.startsWith(ip + ".")) {
                            violations.add(root.relativize(f) + " → " + pkg);
                            break;
                        }
                    }
                }
            }
        }
        assertTrue(violations.isEmpty(), () -> "核心模块 import 了 " + IMPL_LAYER + " 的类型（CR-11.2：实现只能靠"
                + " META-INF/services / -javaagent / 系统属性激活，删掉即降级）:\n" + String.join("\n", violations));
    }

    @Test
    void 模块发现范围不得缩水() throws IOException {
        Path root = repoRoot();
        List<String> names = modules(root).stream().map(p -> p.getFileName().toString()).toList();
        for (String must : MUST_SCAN) {
            assertTrue(names.contains(must),
                    "门禁没扫到 " + must + "（目录调整后 modules() 未同步＝静默放行越界 import）实际=" + names);
        }
        assertTrue(Files.isDirectory(root.resolve(IFACE_LAYER)), "缺少契约层目录 " + IFACE_LAYER + "（CR-11 落位约定已破坏）");
        assertTrue(Files.isDirectory(root.resolve(IMPL_LAYER)), "缺少实现层目录 " + IMPL_LAYER + "（CR-11 落位约定已破坏）");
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
        return allowed(pkg, logImplModule, null);
    }

    /**
     * @param implModule 当前被扫描模块的 artifactId（用于 {@link #IMPL_ONLY_THIRD_PARTY} 例外）
     */
    private static boolean allowed(String pkg, boolean logImplModule, String implModule) {
        if (pkg.startsWith("java.") || pkg.startsWith("dev.harnessj.")) return true;
        for (String j : JDK_EXTRA) if (pkg.startsWith(j)) return true;
        if (pkg.startsWith("org.apache.logging")) return logImplModule;
        String only = implModule == null ? null : IMPL_ONLY_THIRD_PARTY.get(implModule);
        if (only != null && pkg.startsWith(only)) return true;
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

    private static Path moduleDir(String artifactId) {
        for (Path p : List.of(Path.of(IFACE_LAYER, artifactId), Path.of(IMPL_LAYER, artifactId), Path.of(artifactId))) {
            if (Files.isRegularFile(repoRoot().resolve(p).resolve("pom.xml"))) return repoRoot().resolve(p);
        }
        throw new IllegalStateException("找不到模块 " + artifactId + "（CR-11 落位：契约在 " + IFACE_LAYER
                + "/，实现在 " + IMPL_LAYER + "/，核心在根下）");
    }

    /** 模块所属层：根下核心模块返回 ""，契约/实现层返回目录名。 */
    private static String layerOf(Path module) {
        Path parent = module.getParent();
        String name = parent == null ? "" : parent.getFileName().toString();
        return name.equals(IFACE_LAYER) || name.equals(IMPL_LAYER) ? name : "";
    }

    /** 某层（d-interface / d-impl）下所有模块声明的包名，用于「谁不许 import 谁」的前缀判定。 */
    private static Set<String> layerPackages(Path root, String layer) throws IOException {
        Set<String> out = new java.util.HashSet<>();
        Path dir = root.resolve(layer);
        if (!Files.isDirectory(dir)) return out;
        for (Path module : modulesIn(dir)) {
            Path src = module.resolve("src/main/java");
            if (!Files.isDirectory(src)) continue;
            for (Path f : javaFiles(src)) {
                Path rel = src.relativize(f.getParent());
                if (rel.toString().isEmpty()) continue;
                out.add(rel.toString().replace(java.io.File.separatorChar, '.'));
            }
        }
        return out;
    }

    private static List<Path> javaFiles(Path src) throws IOException {
        if (!Files.isDirectory(src)) return List.of();
        try (Stream<Path> files = Files.walk(src)) {
            return files.filter(p -> p.toString().endsWith(".java")).toList();
        }
    }

    private static List<String> importsOf(Path javaFile) throws IOException {
        List<String> out = new ArrayList<>();
        for (String line : Files.readAllLines(javaFile)) {
            Matcher m = IMPORT.matcher(line.strip());
            if (m.find()) out.add(m.group(1));
        }
        return out;
    }

    /**
     * 模块发现：根目录（核心）+ 分层聚合目录（{@code d-interface/}、{@code d-impl/}）下的子模块。
     * 只走深度 2，且必须覆盖 {@link #MUST_SCAN}——由 {@code 模块发现范围不得缩水} 兜住，
     * 免得哪天挪了目录这里静默漏扫，让越界 import 悄悄通过。
     */
    private static List<Path> modules(Path root) throws IOException {
        List<Path> out = new ArrayList<>();
        try (Stream<Path> s = Files.walk(root, 2)) {
            for (Path p : s.toList()) {
                if (!p.getFileName().toString().startsWith("harness-")) continue;
                if (p.startsWith(root.resolve("target"))) continue;
                if (Files.isRegularFile(p.resolve("pom.xml"))) out.add(p);
            }
        }
        out.sort(Comparator.comparing(Path::toString));
        return out;
    }

    private static List<Path> modulesIn(Path layerDir) throws IOException {
        List<Path> out = new ArrayList<>();
        try (Stream<Path> s = Files.list(layerDir)) {
            for (Path p : s.toList()) {
                if (Files.isRegularFile(p.resolve("pom.xml"))) out.add(p);
            }
        }
        out.sort(Comparator.comparing(Path::toString));
        return out;
    }

    private static Path repoRoot() {
        Path p = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        for (int i = 0; i < 4 && p != null; i++, p = p.getParent()) {
            if (Files.isRegularFile(p.resolve("harness-deps/pom.xml"))) return p;
        }
        throw new IllegalStateException("找不到仓库根（harness-deps/pom.xml），当前 " + System.getProperty("user.dir"));
    }
}
