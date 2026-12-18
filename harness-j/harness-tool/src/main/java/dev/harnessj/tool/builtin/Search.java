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
import java.util.TreeSet;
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

    /** 检索意图。四值互斥，决定 rg 的后端 flag 与返回形态。 */
    public enum Mode {
        CONTENT, FILES, COUNT, NO_MATCH_FILES;

        /** 未知值返回 null，由工具层报错让模型自纠——静默回落 content 会让它以为参数生效了。 */
        public static Mode of(String raw) {
            if (raw == null || raw.isBlank()) return CONTENT;
            return switch (raw.trim().toLowerCase()) {
                case "content" -> CONTENT;
                case "files", "files_with_matches", "l" -> FILES;
                case "count", "c" -> COUNT;
                case "no_match_files", "files_without_match" -> NO_MATCH_FILES;
                default -> null;
            };
        }
    }

    /** {@code context=true} 表示这是命中行的邻接上下文，不是命中本身。 */
    public record Match(String file, int line, String text, boolean context) {
    }

    /** FILES / COUNT / NO_MATCH_FILES 形态的逐文件结果（count 在这两种形态下为 0/1）。 */
    public record FileHit(String file, int count) {
    }

    /** rg --json 的 summary 记录（截断时通常收不到）。 */
    public record Stats(long matches, long matchedLines, long bytesSearched, long elapsedMs) {
    }

    public record GlobResult(List<String> files, boolean truncated, boolean partial, boolean timedOut,
                             boolean cancelled, String error) {
        static GlobResult err(String msg) {
            return new GlobResult(List.of(), false, false, false, false, msg);
        }
    }

    /** {@code secretFiltered} = 命中但被密钥策略屏蔽掉的条数（仅 rg 路径能确知"本该命中"）。 */
    public record GrepResult(Mode mode, List<Match> matches, List<FileHit> files, Stats stats,
                             boolean truncated, boolean partial, boolean timedOut, boolean cancelled, String error,
                             int secretFiltered) {
        static GrepResult err(String msg) {
            return new GrepResult(Mode.CONTENT, List.of(), List.of(), null, false, false, false, false, msg, 0);
        }

        List<Match> orEmptyMatches() {
            return matches == null ? List.of() : matches;
        }

        List<FileHit> orEmptyFiles() {
            return files == null ? List.of() : files;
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

    /**
     * 模型给的 limit 钳制：<=0 视为未给（用默认），硬上限 DEF_SEARCH_LIMIT_MAX；
     * context>0 时再压到 CONTEXT_LIMIT——输出行数放大 2N+1 倍，不压就会吃光 50KB 预算。
     */
    public static int resolveLimit(int raw, int def, int context) {
        int n = raw <= 0 ? def : Math.min(raw, ToolDefaults.DEF_SEARCH_LIMIT_MAX);
        return context > 0 ? Math.min(n, ToolDefaults.DEF_SEARCH_GREP_CONTEXT_LIMIT) : n;
    }

    /** rg 是否可用（决定走加速路径还是 Java 兜底）。 */
    public static boolean rgAvailable() {
        return Ripgrep.binary() != null;
    }

    // ==================== glob ====================

    public static GlobResult glob(Ctx ctx, Path root, String pattern, int limit, long timeoutMs) {
        if (pattern == null || pattern.isBlank()) return GlobResult.err("缺少 pattern 参数");
        if (root == null || !Files.isDirectory(root)) return GlobResult.err("搜索目录不存在: " + root);
        root = root.toAbsolutePath().normalize();   // walk 兜底里 relativize 要求两侧同类型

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
                        if (m.matches(FS.getPath(rel))) {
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
     * 对齐 rg 的 glob 语义，三条候选按序试：
     * ① 原样（含 `/` 即锚定到搜索根，如 src/**&#47;*.java）；
     * ② 不含 `/` 时按 basename 匹配任意层级（rg 行为，Java glob 没有）；
     * ③ 以 `**&#47;` 开头时再试去掉前缀的版本，让根层文件也命中（Java 的 `**&#47;` 必须有个 `/`）。
     * 匹配对象必须是相对路径本身，不能加前缀目录，否则锚定模式全废。
     */
    private static List<PathMatcher> globMatchers(String pattern) {
        List<PathMatcher> ms = new ArrayList<>(3);
        ms.add(FS.getPathMatcher("glob:" + pattern));
        if (!pattern.contains("/")) ms.add(FS.getPathMatcher("glob:**/" + pattern));
        if (pattern.startsWith("**/")) ms.add(FS.getPathMatcher("glob:" + pattern.substring(3)));
        return ms;
    }

    /**
     * 密钥文件屏蔽：RuleSet 里虽有 {@code read/*.env → ASK}，但该规则当前**无执行路径**——
     * ReadTool 全程不调用 AskGateway（见 ReadTool.java），AgentEngine 的规则预检又只覆盖
     * bash 分支（AgentEngine.runOneTool 里的 "bash".equals(c.name)），所以 read_file 读 .env
     * 实际不拦。grep 若开了 --hidden 就会把密钥内容整段吐进上下文，这道结果侧过滤是目前
     * 唯一的防线（不是"防绕过审批"，而是唯一拦截点）。只留 example/sample/template 这类模板。
     * 注意不能用 rg 的 --glob 白名单做这件事：任何非 ! 的 --glob 会把 rg 切成白名单模式，
     * 普通文件全部搜不到（实测）。所以在结果侧过滤。
     */
    static boolean isSecretPath(String rel) {
        int slash = rel.lastIndexOf('/');
        String name = slash < 0 ? rel : rel.substring(slash + 1);
        if (name.equals(".env")) return true;
        if (name.startsWith(".env.") && !name.equals(".env.example") && !name.equals(".env.sample")
                && !name.equals(".env.template") && !name.equals(".env.dist")) return true;
        return name.equals("id_rsa") || name.equals("id_ed25519");
    }

    // ==================== grep ====================

    /**
     * {@code file} 非空 = 只搜 root 下这一个文件；{@code context} 仅在 mode=CONTENT 生效。
     */
    public static GrepResult grep(Ctx ctx, Path root, String pattern, String include, String file, Mode mode,
                                  int context, int limit, long timeoutMs) {
        if (pattern == null || pattern.isBlank()) return GrepResult.err("缺少 pattern 参数");
        if (root == null || !Files.isDirectory(root)) return GrepResult.err("搜索目录不存在: " + root);
        root = root.toAbsolutePath().normalize();
        Mode m = mode == null ? Mode.CONTENT : mode;
        if (m != Mode.CONTENT) context = 0;

        if (rgAvailable()) return grepRg(ctx, root, pattern, include, file, m, context, limit, timeoutMs);
        return grepWalk(ctx, root, pattern, include, file, m, context, limit, timeoutMs);
    }

    private static GrepResult grepRg(Ctx ctx, Path root, String pattern, String include, String file, Mode mode,
                                     int context, int limit, long timeoutMs) {
        // -l/-c/--files-without-match 会让 rg 直接吐纯文本行（--json 被忽略），故按 mode 分两套解析。
        List<String> args = new ArrayList<>(List.of("--no-config", "--hidden", "--no-messages", "--smart-case"));
        switch (mode) {
            case CONTENT -> {
                args.add("--json");
                if (context > 0) args.add("--context=" + context);
            }
            case FILES -> args.add("--files-with-matches");
            case COUNT -> args.add("--count");
            case NO_MATCH_FILES -> args.add("--files-without-match");
        }
        if (include != null && !include.isBlank()) args.add("--glob=" + include);
        args.addAll(pruneGlobs());
        args.add("--");
        args.add(pattern);
        args.add(file == null ? "." : file);

        // limit 数的是"命中"，上下文行搭车不占额度（否则 context=2 时 30 的额度只换 10 个命中）。
        // begin/end/summary 同样不占。[OC ripgrep.ts:117-127 先 filter 再 take]
        java.util.function.Predicate<String> countable = mode == Mode.CONTENT
                ? line -> line.contains("\"type\":\"match\"")
                : null;
        Ripgrep.Run r = Ripgrep.run(ctx, root, args, limit, timeoutMs, countable);
        if (r.cancelled()) return new GrepResult(mode, List.of(), List.of(), null, false, false, false, true, null, 0);
        if (r.exitCode() == 2 && Ripgrep.isInvalidPattern(r.stderr()))
            return GrepResult.err("正则语法错误 (ERR_BAD_PATTERN): " + r.stderr());
        if (r.exitCode() > 2 && r.lines().isEmpty()) return GrepResult.err("ripgrep 失败: " + r.stderr());

        if (mode != Mode.CONTENT) {
            List<FileHit> hits = new ArrayList<>(r.lines().size());
            for (String line : relPaths(root, r.lines())) {
                int sep = line.lastIndexOf(':');
                if (mode == Mode.COUNT && sep > 0 && sep < line.length() - 1) {
                    String tail = line.substring(sep + 1);
                    if (tail.chars().allMatch(Character::isDigit)) {
                        hits.add(new FileHit(line.substring(0, sep), Integer.parseInt(tail)));
                        continue;
                    }
                }
                hits.add(new FileHit(mode == Mode.COUNT ? line : line, 0));
            }
            return new GrepResult(mode, List.of(), hits, null, r.truncated(), r.partial(), r.timedOut(), false, null, 0);
        }

        List<Match> hits = new ArrayList<>(r.lines().size());
        int[] secret = {0};
        Stats stats = null;
        for (String line : r.lines()) {
            if (line.length() > ToolDefaults.DEF_SEARCH_MAX_RECORD_BYTES) continue;
            JsonNode n;
            try {
                n = MAPPER.readTree(line);
            } catch (IOException bad) {
                continue;
            }
            String type = n.path("type").asText();
            if ("summary".equals(type)) stats = parseRgSummary(n);
            Match m = parseRgMatch(n, type);
            if (m == null) continue;
            if (isSecretPath(m.file())) secret[0]++;
            else hits.add(m);
        }
        return new GrepResult(mode, hits, List.of(), stats, r.truncated(), r.partial(), r.timedOut(), false, null, secret[0]);
    }

    /** rg --json 的 match/context 记录 → Match；其余类型返回 null。[OC ripgrep.ts:218-252] */
    private static Match parseRgMatch(JsonNode n, String type) {
        if (!"match".equals(type) && !"context".equals(type)) return null;
        JsonNode d = n.path("data");
        String file = d.path("path").path("text").asText("");
        if (file.isEmpty()) return null;
        if (file.startsWith("./")) file = file.substring(2);
        String text = d.path("lines").path("text").asText("");
        if (text.endsWith("\n") || text.endsWith("\r")) text = text.substring(0, text.length() - 1);
        if (text.length() > ToolDefaults.DEF_SEARCH_GREP_LINE_MAX)
            text = text.substring(0, ToolDefaults.DEF_SEARCH_GREP_LINE_MAX) + "...";
        return new Match(file.replace('\\', '/'), d.path("line_number").asInt(0), text, "context".equals(type));
    }

    private static Stats parseRgSummary(JsonNode n) {
        JsonNode st = n.path("data").path("stats");
        return new Stats(st.path("matches").asLong(0), st.path("matched_lines").asLong(0),
                st.path("bytes_searched").asLong(0),
                Math.round(n.path("data").path("elapsed_total").path("secs").asDouble(0) * 1000));
    }

    /**
     * 纯 Java 兜底：语义对齐 rg（smart-case、context 邻接行、四种 mode），并同样受 limit/deadline 约束。
     * NO_MATCH_FILES 与 rg 一致——必须真读完文件才能判定"没有"。
     */
    private static GrepResult grepWalk(Ctx ctx, Path root, String pattern, String include, String onlyFile,
                                       Mode mode, int context, int limit, long timeoutMs) {
        Pattern re;
        try {
            int flags = smartCase(pattern) ? Pattern.CASE_INSENSITIVE : 0;
            re = Pattern.compile(pattern, flags);
        } catch (PatternSyntaxException e) {
            return GrepResult.err("正则语法错误 (ERR_BAD_PATTERN): " + e.getMessage());
        }
        List<PathMatcher> includes = include == null || include.isBlank() ? List.of() : globMatchers(include);
        List<Match> hits = new ArrayList<>();
        List<FileHit> fileHits = new ArrayList<>();
        long deadline = System.currentTimeMillis() + timeoutMs;
        AtomicBoolean truncated = new AtomicBoolean();
        AtomicBoolean timedOut = new AtomicBoolean();
        AtomicBoolean cancelled = new AtomicBoolean();
        int[] scanned = {0};
        int[] matchedTotal = {0};
        int[] secretTotal = {0};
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
                    if (onlyFile != null && !onlyFile.equals(rel)) return FileVisitResult.CONTINUE;
                    if (!includes.isEmpty() && !anyMatch(includes, rel)) return FileVisitResult.CONTINUE;
                    if (isBinary(f)) return FileVisitResult.CONTINUE;

                    List<String> lines = new ArrayList<>();
                    try (BufferedReader br = new BufferedReader(
                            new InputStreamReader(Files.newInputStream(f), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) {
                            if (line.length() > ToolDefaults.DEF_SEARCH_GREP_LINE_MAX)
                                line = line.substring(0, ToolDefaults.DEF_SEARCH_GREP_LINE_MAX) + "...";
                            lines.add(line);
                        }
                    } catch (IOException e) {
                        return FileVisitResult.CONTINUE;   // 单文件读不了不阻断整体搜索
                    }

                    List<Integer> matched = new ArrayList<>();
                    for (int i = 0; i < lines.size(); i++) {
                        if (re.matcher(lines.get(i)).find()) {
                            matched.add(i);
                            if (mode != Mode.CONTENT && mode != Mode.COUNT) break;
                        }
                    }
                    // 密钥文件：读但不产出，只记"本该命中几条"，与 rg 路径语义一致
                    if (isSecretPath(rel)) {
                        if (mode != Mode.NO_MATCH_FILES && !matched.isEmpty()) {
                            secretTotal[0] += mode == Mode.CONTENT ? matched.size() : 1;
                        }
                        return FileVisitResult.CONTINUE;
                    }
                    if (mode == Mode.NO_MATCH_FILES) {
                        if (matched.isEmpty()) fileHits.add(new FileHit(rel, 0));
                        return keepGoing(fileHits.size(), limit, truncated, cancelled);
                    }
                    if (mode == Mode.FILES) {
                        if (!matched.isEmpty()) fileHits.add(new FileHit(rel, 0));
                        return keepGoing(fileHits.size(), limit, truncated, cancelled);
                    }
                    if (mode == Mode.COUNT) {
                        if (!matched.isEmpty()) fileHits.add(new FileHit(rel, matched.size()));
                        return keepGoing(fileHits.size(), limit, truncated, cancelled);
                    }

                    appendWithContext(hits, rel, lines, matched, context);
                    matchedTotal[0] += matched.size();
                    if (matchedTotal[0] >= limit) {
                        truncated.set(true);
                        return FileVisitResult.TERMINATE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            return new GrepResult(mode, hits, fileHits, null, truncated.get(), true, timedOut.get(),
                    cancelled.get(), "遍历失败: " + e.getMessage(), secretTotal[0]);
        }
        if (cancelled.get()) return new GrepResult(mode, List.of(), List.of(), null, false, false, false, true, null, 0);
        return new GrepResult(mode, hits, fileHits, null, truncated.get(), false, timedOut.get(), false, null, secretTotal[0]);
    }

    private static FileVisitResult keepGoing(int got, int limit, AtomicBoolean truncated, AtomicBoolean cancelled) {
        if (cancelled.get()) return FileVisitResult.TERMINATE;
        if (got >= limit) {
            truncated.set(true);
            return FileVisitResult.TERMINATE;
        }
        return FileVisitResult.CONTINUE;
    }

    /** 命中行 ±context 邻接行，重叠区间自动合并（与 rg 的分组行为一致）。 */
    private static void appendWithContext(List<Match> out, String rel, List<String> lines,
                                          List<Integer> matched, int context) {
        Set<Integer> want = new TreeSet<>();
        for (int idx : matched) {
            for (int i = Math.max(0, idx - context); i <= Math.min(lines.size() - 1, idx + context); i++) {
                want.add(i);
            }
        }
        Set<Integer> hits = new HashSet<>(matched);
        for (int i : want) {
            if (hits.contains(i) || context == 0) out.add(new Match(rel, i + 1, lines.get(i), false));
            else out.add(new Match(rel, i + 1, lines.get(i), true));
        }
    }

    /** rg 的 --smart-case 等价：pattern 全小写才忽略大小写。 */
    private static boolean smartCase(String pattern) {
        for (int i = 0; i < pattern.length(); i++) {
            if (Character.isUpperCase(pattern.charAt(i))) return false;
        }
        return true;
    }

    private static boolean anyMatch(List<PathMatcher> matchers, String rel) {
        for (PathMatcher m : matchers) {
            if (m.matches(FS.getPath(rel))) return true;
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
