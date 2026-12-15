package dev.harnessj.tool.builtin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.harnessj.common.ToolDefaults;
import dev.harnessj.ctx.Ctx;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 文件检索门面：rg 优先，无 rg 时退回纯 Java 遍历。[OC core/ripgrep.ts + filesystem/search.ts]
 *
 * <p>两条路径共用同一条铁律——<b>凑够 limit 立刻收工，绝不等遍历结束</b>。
 * rg 走"读满 limit+1 行就杀进程"；Java 兜底走 walkFileTree 的 {@code TERMINATE} + deadline 双保险。
 */
public final class Search {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final FileSystem FS = FileSystems.getDefault();

    public record Match(String file, int line, String text) {
    }

    public record GlobResult(List<String> files, boolean truncated, boolean partial, boolean timedOut,
                             boolean cancelled, String error) {
        static GlobResult err(String msg) {
            return new GlobResult(List.of(), false, false, false, false, msg);
        }
    }

    public record GrepResult(List<Match> matches, boolean truncated, boolean partial, boolean timedOut,
                             boolean cancelled, String error) {
        static GrepResult err(String msg) {
            return new GrepResult(List.of(), false, false, false, false, msg);
        }
    }

    private Search() {
    }

    /**
     * rg 侧剪枝：与 Java 兜底共用同一份重目录清单。
     * rg 只在 git 仓库里靠 .gitignore，裸目录/家目录下单靠它照样会把 node_modules 扫穿。
     */
    private static List<String> pruneGlobs() {
        List<String> out = new ArrayList<>(ToolDefaults.DEF_SEARCH_SKIP_DIRS.length + 1);
        out.add("--glob=!**/.git/**");
        for (String d : ToolDefaults.DEF_SEARCH_SKIP_DIRS) out.add("--glob=!**/" + d + "/**");
        return out;
    }

    /** rg 是否可用（决定走加速路径还是 Java 兜底）。 */
    public static boolean rgAvailable() {
        return Ripgrep.binary() != null;
    }

    // ==================== glob ====================

    public static GlobResult glob(Ctx ctx, Path root, String pattern, int limit, long timeoutMs) {
        if (pattern == null || pattern.isBlank()) return GlobResult.err("缺少 pattern 参数");
        if (root == null || !Files.isDirectory(root)) return GlobResult.err("搜索目录不存在: " + root);

        if (rgAvailable()) {
            List<String> args = new ArrayList<>(List.of("--no-config", "--files", "--glob=" + pattern));
            args.addAll(pruneGlobs());
            args.add(".");
            Ripgrep.Run r = Ripgrep.run(ctx, root, args, limit, timeoutMs);
            if (r.cancelled()) return new GlobResult(List.of(), false, false, false, true, "搜索被取消");
            if (r.timedOut())
                return new GlobResult(relPaths(root, r.lines()), false, true, true, false, null);
            if (r.exitCode() == 2 && Ripgrep.isInvalidPattern(r.stderr()))
                return GlobResult.err("glob 模式非法: " + r.stderr());
            if (r.exitCode() > 2) return GlobResult.err("ripgrep 失败: " + r.stderr());
            return new GlobResult(relPaths(root, r.lines()), r.truncated(), r.partial(), false, false, null);
        }
        return globWalk(ctx, root, pattern, limit, timeoutMs);
    }

    /** rg 以 `.` 为根输出 `./a/b`，统一成相对 root 的 POSIX 风格路径。[OC ripgrep.ts:169-175] */
    private static List<String> relPaths(Path root, List<String> raw) {
        List<String> out = new ArrayList<>(raw.size());
        for (String line : raw) {
            String rel = line.replace('\\', '/');
            if (rel.startsWith("./")) rel = rel.substring(2);
            else if (rel.startsWith("/")) rel = root.toAbsolutePath().normalize().relativize(Path.of(rel)).toString();
            if (!rel.isBlank()) out.add(rel);
        }
        return out;
    }

    private static GlobResult globWalk(Ctx ctx, Path root, String pattern, int limit, long timeoutMs) {
        List<PathMatcher> matchers = globMatchers(pattern);
        List<String> out = new ArrayList<>();
        long deadline = System.currentTimeMillis() + timeoutMs;
        AtomicBoolean truncated = new AtomicBoolean();
        AtomicBoolean timedOut = new AtomicBoolean();
        AtomicBoolean cancelled = new AtomicBoolean();
        try {
            Files.walkFileTree(root, new HashSet<>(), Integer.MAX_VALUE, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (dir != root && isPruned(dir)) return FileVisitResult.SKIP_SUBTREE;
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (System.currentTimeMillis() > deadline) {
                        timedOut.set(true);
                        return FileVisitResult.TERMINATE;
                    }
                    if (ctx != null && ctx.isCancelled()) {
                        cancelled.set(true);
                        return FileVisitResult.TERMINATE;
                    }
                    String rel = root.relativize(file.toAbsolutePath().normalize()).toString().replace('\\', '/');
                    for (PathMatcher m : matchers) {
                        if (m.matches(FS.getPath("x", rel))) {
                            out.add(rel);
                            if (out.size() >= limit) {
                                truncated.set(true);
                                return FileVisitResult.TERMINATE;
                            }
                            return FileVisitResult.CONTINUE;
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;   // 无权限/坏软链跳过即可
                }
            });
        } catch (IOException e) {
            return new GlobResult(out, truncated.get(), true, timedOut.get(), cancelled.get(),
                    "遍历失败: " + e.getMessage());
        }
        if (cancelled.get()) return new GlobResult(List.of(), false, false, false, true, "搜索被取消");
        return new GlobResult(out, truncated.get(), false, timedOut.get(), false, null);
    }

    private static boolean isPruned(Path dir) {
        String name = dir.getFileName() == null ? "" : dir.getFileName().toString();
        for (String s : ToolDefaults.DEF_SEARCH_SKIP_DIRS) {
            if (s.equals(name)) return true;
        }
        return false;
    }

    /**
     * rg 的 glob 语义：不含 `/` 的模式按 basename 匹配任意层级。Java glob 没这行为，补上。
     */
    private static List<PathMatcher> globMatchers(String pattern) {
        List<PathMatcher> ms = new ArrayList<>(3);
        ms.add(FS.getPathMatcher("glob:" + pattern));
        if (!pattern.contains("/")) ms.add(FS.getPathMatcher("glob:**/" + pattern));
        if (pattern.startsWith("**/")) ms.add(FS.getPathMatcher("glob:" + pattern.substring(3)));
        return ms;
    }

    // ==================== grep ====================

    /** {@code file} 非空 = 只搜 root 下的这一个文件（read_file 传绝对单文件时用）。 */
    public static GrepResult grep(Ctx ctx, Path root, String pattern, String include, String file,
                                  int limit, long timeoutMs) {
        if (pattern == null || pattern.isBlank()) return GrepResult.err("缺少 pattern 参数");
        if (root == null || !Files.isDirectory(root)) return GrepResult.err("搜索目录不存在: " + root);

        if (rgAvailable()) return grepRg(ctx, root, pattern, include, file, limit, timeoutMs);
        return grepWalk(ctx, root, pattern, include, file, limit, timeoutMs);
    }

    private static GrepResult grepRg(Ctx ctx, Path root, String pattern, String include, String file,
                                     int limit, long timeoutMs) {
        List<String> args = new ArrayList<>(List.of("--no-config", "--json", "--hidden", "--no-messages"));
        if (include != null && !include.isBlank()) args.add("--glob=" + include);
        args.addAll(pruneGlobs());
        args.add("--");
        args.add(pattern);
        args.add(file == null ? "." : file);

        Ripgrep.Run r = Ripgrep.run(ctx, root, args, limit, timeoutMs);
        if (r.cancelled()) return GrepResult.err("搜索被取消");
        if (r.exitCode() == 2 && Ripgrep.isInvalidPattern(r.stderr()))
            return GrepResult.err("正则语法错误 (ERR_BAD_PATTERN): " + r.stderr());
        if (r.exitCode() > 2 && r.lines().isEmpty()) return GrepResult.err("ripgrep 失败: " + r.stderr());

        List<Match> hits = new ArrayList<>(r.lines().size());
        for (String line : r.lines()) {
            if (line.length() > ToolDefaults.DEF_SEARCH_MAX_RECORD_BYTES) continue;
            Match m = parseRgMatch(line);
            if (m != null) hits.add(m);
        }
        return new GrepResult(hits, r.truncated(), r.partial(), r.timedOut(), false, null);
    }

    /** rg --json 的一行 → Match（非 match 记录返回 null）。[OC ripgrep.ts:218-252] */
    private static Match parseRgMatch(String line) {
        try {
            JsonNode n = MAPPER.readTree(line);
            if (!"match".equals(n.path("type").asText())) return null;
            JsonNode d = n.path("data");
            String file = d.path("path").path("text").asText("");
            if (file.isEmpty()) return null;
            if (file.startsWith("./")) file = file.substring(2);
            String text = d.path("lines").path("text").asText("");
            if (text.endsWith("\n") || text.endsWith("\r")) text = text.substring(0, text.length() - 1);
            if (text.length() > ToolDefaults.DEF_SEARCH_GREP_LINE_MAX)
                text = text.substring(0, ToolDefaults.DEF_SEARCH_GREP_LINE_MAX) + "...";
            return new Match(file.replace('\\', '/'), d.path("line_number").asInt(0), text);
        } catch (IOException e) {
            return null;
        }
    }

    private static GrepResult grepWalk(Ctx ctx, Path root, String pattern, String include, String file,
                                       int limit, long timeoutMs) {
        Pattern re;
        try {
            re = Pattern.compile(pattern);
        } catch (PatternSyntaxException e) {
            return GrepResult.err("正则语法错误 (ERR_BAD_PATTERN): " + e.getMessage());
        }
        List<PathMatcher> includes = include == null || include.isBlank() ? List.of() : globMatchers(include);
        List<Match> hits = new ArrayList<>();
        long deadline = System.currentTimeMillis() + timeoutMs;
        AtomicBoolean truncated = new AtomicBoolean();
        AtomicBoolean timedOut = new AtomicBoolean();
        AtomicBoolean cancelled = new AtomicBoolean();
        int[] scanned = {0};
        try {
            Files.walkFileTree(root, new HashSet<>(), Integer.MAX_VALUE, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (dir != root && isPruned(dir)) return FileVisitResult.SKIP_SUBTREE;
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path f, BasicFileAttributes attrs) throws IOException {
                    if (ctx != null && ctx.isCancelled()) {
                        cancelled.set(true);
                        return FileVisitResult.TERMINATE;
                    }
                    if (System.currentTimeMillis() > deadline || ++scanned[0] > ToolDefaults.DEF_SEARCH_SCAN_FILES_MAX) {
                        timedOut.set(true);
                        return FileVisitResult.TERMINATE;
                    }
                    if (attrs.size() > ToolDefaults.DEF_SEARCH_GREP_FILE_MAX_BYTES) return FileVisitResult.CONTINUE;
                    String rel = root.relativize(f.toAbsolutePath().normalize()).toString().replace('\\', '/');
                    if (file != null && !file.equals(rel)) return FileVisitResult.CONTINUE;
                    if (!includes.isEmpty() && !anyMatch(includes, rel)) return FileVisitResult.CONTINUE;
                    if (isBinary(f)) return FileVisitResult.CONTINUE;
                    int ln = 0;
                    try (BufferedReader br = new BufferedReader(
                            new InputStreamReader(Files.newInputStream(f), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) {
                            ln++;
                            if (!re.matcher(line).find()) continue;
                            if (line.length() > ToolDefaults.DEF_SEARCH_GREP_LINE_MAX)
                                line = line.substring(0, ToolDefaults.DEF_SEARCH_GREP_LINE_MAX) + "...";
                            hits.add(new Match(rel, ln, line));
                            if (hits.size() >= limit) {
                                truncated.set(true);
                                return FileVisitResult.TERMINATE;
                            }
                        }
                    } catch (IOException e) {
                        /* 单文件读不了不阻断整体搜索 */
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            return new GrepResult(hits, truncated.get(), true, timedOut.get(), cancelled.get(), "遍历失败: " + e.getMessage());
        }
        if (cancelled.get()) return GrepResult.err("搜索被取消");
        return new GrepResult(hits, truncated.get(), false, timedOut.get(), false, null);
    }

    private static boolean anyMatch(List<PathMatcher> matchers, String rel) {
        for (PathMatcher m : matchers) {
            if (m.matches(FS.getPath("x", rel))) return true;
        }
        return false;
    }

    private static boolean isBinary(Path file) {
        byte[] head = new byte[ToolDefaults.DEF_READ_SNIFF_BYTES];
        int read;
        try (InputStream in = Files.newInputStream(file)) {
            read = in.read(head);
        } catch (IOException e) {
            return true;
        }
        if (read <= 0) return false;
        int nonPrint = 0;
        for (int i = 0; i < read; i++) {
            int b = head[i] & 0xff;
            if (b == 0) return true;
            if (b < 9 || (b > 13 && b < 32)) nonPrint++;
        }
        return (double) nonPrint / read > ToolDefaults.DEF_BINARY_NONPRINTABLE_RATIO;
    }
}
