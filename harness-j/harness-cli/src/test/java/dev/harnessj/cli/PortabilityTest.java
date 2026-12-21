package dev.harnessj.cli;

import dev.harnessj.common.RepoPaths;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 可移植性闸门：源码/脚本/配置模板里不得出现"某台机器某个账号的绝对路径"。
 *
 * <p>为什么要有这条测试（而不是改完就算）：这类常量的失效方式是<b>静默</b>的——
 * 换机器后 {@code /Users/xxx/...} 指向空气，前端 404、飞书读不到配置、ASR 探测失败，
 * 但进程照常起来、日志里只有一句"未找到"，没人会把它归因到某行硬编码路径上。
 * 本工程历史上就是这么攒出三处兜底常量的（webDir、feishu、whisper），2026-12-21 才清干净。
 * 有这道闸门，以后有人图省事再写死，构建期就会被拦下。
 *
 * <p>口径（刻意保守，宁可漏报也不要误伤）：
 * <ul>
 *   <li>只查 {@code /Users/<账号>} 与 {@code /home/<账号>} 这种"明确指向某人的家目录"的写法；
 *       {@code /usr} {@code /opt} {@code /var} 等系统级路径是合法的，不查。</li>
 *   <li>{@code /Users/xxx}、{@code $HOME}、{@code <仓库根>} 这类占位/示例不算违规（注释里作反例说明用）。</li>
 *   <li>不查 .md：历史排障记录里保留当时的真实路径是有价值的现场信息，
 *       且文档不会被执行，坏了也不影响运行。</li>
 * </ul>
 */
class PortabilityTest {

    /** 家目录类硬编码：/Users/<名> 或 /home/<名>，名为占位符 xxx 时放过。 */
    private static final Pattern USER_HOME = Pattern.compile("/(Users|home)/([A-Za-z0-9._-]{1,32})");
    /** 允许出现的占位/示例名（文档与注释里的反例）。 */
    private static final Set<String> ALLOWED = Set.of("xxx", "XXXX", "example", "user", "$USER", "{user}");
    /** 要扫的文件类型：会真的被执行/加载的那些。 */
    private static final Set<String> SUFFIXES = Set.of(".java", ".sh", ".js", ".mjs", ".conf", ".example", ".json", ".xml", ".properties", ".yml", ".yaml");
    /** 跳过目录：构建产物、IDE、依赖，以及"带日期的历史归档文档"所在层。 */
    private static final Set<String> SKIP_DIRS = Set.of("target", ".git", ".idea", ".harness", "node_modules",
            "surefire-reports", "历史迭代", "暂时不确定", "self");

    @Test
    void noHardcodedUserHomePaths() throws IOException {
        Path root = RepoPaths.repoRoot();
        org.junit.jupiter.api.Assumptions.assumeTrue(root != null && Files.isDirectory(root),
                "推断不到仓库根（非常规部署），跳过闸门");

        List<Path> bases = new ArrayList<>();
        for (String d : List.of("harness-j", "harness-front")) {
            if (Files.isDirectory(root.resolve(d))) bases.add(root.resolve(d));
        }
        if (bases.isEmpty()) return;   // 单工程 checkout（另一个不在），跳过而非失败

        List<String> hits = new ArrayList<>();
        for (Path base : bases) {
            try (Stream<Path> walk = Files.walk(base)) {
                for (Path f : walk.toList()) {
                    if (!Files.isRegularFile(f)) continue;
                    String name = f.getFileName().toString();
                    if (SUFFIXES.stream().noneMatch(name::endsWith)) continue;
                    if (relativeHasSkip(base.relativize(f))) continue;
                    scan(f, base, hits);
                }
            }
        }
        assertTrue(hits.isEmpty(),
                "发现账号/机器专有的绝对路径（换机器会静默失效）。请改成 RepoPaths 推断、$HOME/~ 相对写法或候选表：\n"
                        + String.join("\n", hits));
    }

    private static boolean relativeHasSkip(Path rel) {
        for (Path seg : rel) if (SKIP_DIRS.contains(seg.toString())) return true;
        return false;
    }

    private static void scan(Path f, Path base, List<String> hits) {
        List<String> lines;
        try {
            lines = Files.readAllLines(f);
        } catch (Exception notText) {
            return;   // 二进制/编码异常：不参与扫描
        }
        for (int i = 0; i < lines.size(); i++) {
            Matcher m = USER_HOME.matcher(lines.get(i));
            while (m.find()) {
                String who = m.group(2);
                if (ALLOWED.contains(who)) continue;
                // 运行时取来的家目录拼接不算违规：那说明值来自 user.home/$HOME
                if (lines.get(i).contains("user.home") || lines.get(i).contains("RepoPaths.home")) continue;
                if (lines.get(i).contains("homedir") || lines.get(i).contains("getenv(\"HOME\")")) continue;
                hits.add("  " + base.relativize(f) + ":" + (i + 1) + "  " + lines.get(i).strip());
                return;   // 一个文件报一次就够，别刷几十行
            }
        }
    }
}
