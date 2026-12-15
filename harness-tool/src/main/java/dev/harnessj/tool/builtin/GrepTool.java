package dev.harnessj.tool.builtin;

import dev.harnessj.common.ToolDefaults;
import dev.harnessj.common.ToolNames;
import dev.harnessj.common.prompts.ToolPrompts;
import dev.harnessj.schema.ToolDefinition;
import dev.harnessj.tool.BaseTool;
import dev.harnessj.tool.ToolOutput;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * grep：按正则搜文件内容。[OC tool/grep.ts][详细设计 §5.4]
 *
 * <p>四种形态（mode）：content 看代码（可带 context 邻接行）、files 只列文件、count 数命中、
 * no_match_files 反向找"没提到 X 的文件"。全部受同一条有界铁律约束：凑够 limit 立刻杀 rg 进程。
 */
public final class GrepTool implements BaseTool {

    @Override
    public String name() {
        return ToolNames.GREP;
    }

    @Override
    public String permissionKey() {
        return ToolNames.GREP;
    }

    @Override
    public boolean readOnly() {
        return true;
    }

    @Override
    public ToolDefinition definition() {
        return new ToolDefinition(name(), ToolPrompts.GREP_DESCRIPTION, ToolPrompts.GREP_SCHEMA);
    }

    @Override
    public ToolOutput execute(Context ctx) {
        String pattern = ctx.str("pattern", null);
        if (pattern == null || pattern.isBlank()) return ToolOutput.error(ToolPrompts.SEARCH_MISSING_PATTERN);
        Path raw = Paths.resolveIn(ctx.workDir(), ctx.str("path", null));
        Path target = raw == null ? ctx.workDir() : raw;
        if (!Files.exists(target)) return ToolOutput.error(String.format(ToolPrompts.SEARCH_BAD_PATH, target));
        boolean dir = Files.isDirectory(target);
        Path root = (dir ? target : target.getParent()).toAbsolutePath().normalize();
        String file = dir ? null : target.getFileName().toString();

        String modeRaw = ctx.str("mode", null);
        Search.Mode mode = Search.Mode.of(modeRaw);
        if (mode == null) return ToolOutput.error(String.format(ToolPrompts.SEARCH_BAD_MODE, modeRaw));
        int context = mode == Search.Mode.CONTENT
                ? Math.min(Math.max(0, ctx.integer("context", 0)), ToolDefaults.DEF_SEARCH_GREP_CONTEXT_MAX) : 0;
        int limit = Search.resolveLimit(ctx.integer("limit", 0), ToolDefaults.DEF_SEARCH_GREP_LIMIT, context);

        Search.GrepResult r = Search.grep(ctx.ctx(), root, pattern, ctx.str("include", null), file,
                mode, context, limit, ToolDefaults.DEF_SEARCH_TIMEOUT_MS);
        if (r.error() != null) {
            return ToolOutput.error(r.cancelled() ? ToolPrompts.SEARCH_CANCELLED : r.error());
        }
        ToolOutput out = switch (mode) {
            case CONTENT -> renderContent(pattern, root, r, context, limit);
            case FILES, NO_MATCH_FILES -> renderFiles(pattern, root, r, limit, mode == Search.Mode.NO_MATCH_FILES);
            case COUNT -> renderCount(pattern, root, r, limit);
        };
        out = out.withMeta("mode", mode.name().toLowerCase()).withMeta("limit", limit)
                .withMeta("truncated", r.truncated())
                .withMeta("timedOut", r.timedOut())
                .withMeta("secretFiltered", r.secretFiltered());
        Search.Stats st = r.stats();
        if (st != null) {
            out = out.withMeta("rgMatches", st.matches()).withMeta("bytesSearched", st.bytesSearched())
                    .withMeta("rgElapsedMs", st.elapsedMs());
        }
        return out;
    }

    private ToolOutput renderContent(String pattern, Path root, Search.GrepResult r, int context, int limit) {
        List<Search.Match> hits = r.orEmptyMatches();
        if (hits.isEmpty()) return ToolOutput.ok(pattern, emptyTail(r)).withMeta("matches", 0);
        long matched = hits.stream().filter(m -> !m.context()).count();

        StringBuilder sb = new StringBuilder(ToolPrompts.GREP_FOUND_PREFIX).append(matched)
                .append(ToolPrompts.GREP_MATCHES_WORD);
        if (context > 0) sb.append(" (+/-").append(context).append(" 行上下文)");
        if (r.truncated()) sb.append(" (more matches available)");
        String current = "";
        int prevLine = -999;
        for (Search.Match m : hits) {
            String abs = root.resolve(m.file()).toString();
            if (!abs.equals(current)) {
                if (!current.isEmpty()) sb.append('\n');
                current = abs;
                sb.append('\n').append(abs).append(ToolPrompts.GREP_FILE_SUFFIX);
                prevLine = -999;
            } else if (context > 0 && m.line() > prevLine + 1) {
                sb.append(ToolPrompts.GREP_GROUP_GAP);   // 与 rg 一致：不连续的上下文分组加分隔
            }
            sb.append('\n');
            if (m.context())
                sb.append(ToolPrompts.GREP_CONTEXT_MARK).append(m.line()).append(ToolPrompts.GREP_CONTEXT_DASH)
                        .append(m.text());
            else sb.append(ToolPrompts.GREP_LINE_PREFIX).append(m.line()).append(": ").append(m.text());
            prevLine = m.line();
        }
        sb.append(notes(r, limit, context > 0));
        return ToolOutput.ok(pattern, sb.toString()).withMeta("matches", hits.size()).withMeta("matched", (int) matched);
    }

    private ToolOutput renderFiles(String pattern, Path root, Search.GrepResult r, int limit, boolean inverted) {
        List<Search.FileHit> files = r.orEmptyFiles();
        if (files.isEmpty()) {
            String msg = inverted ? ToolPrompts.SEARCH_ALL_MATCH + timeoutTail(r) : emptyTail(r);
            return ToolOutput.ok(pattern, msg).withMeta("files", 0);
        }
        StringBuilder sb = new StringBuilder(inverted
                ? "共 " + files.size() + " 个文件不含该模式" : ToolPrompts.GREP_FOUND_PREFIX + files.size()
                + " 个文件命中");
        if (r.truncated()) sb.append(" (more results available)");
        for (Search.FileHit f : files) sb.append('\n').append(root.resolve(f.file()));
        sb.append(notes(r, limit, false));
        return ToolOutput.ok(pattern, sb.toString()).withMeta("files", files.size());
    }

    private ToolOutput renderCount(String pattern, Path root, Search.GrepResult r, int limit) {
        List<Search.FileHit> files = new ArrayList<>(r.orEmptyFiles());
        if (files.isEmpty()) return ToolOutput.ok(pattern, emptyTail(r)).withMeta("files", 0).withMeta("matches", 0);
        files.sort(Comparator.comparingInt(Search.FileHit::count).reversed());
        int total = files.stream().mapToInt(Search.FileHit::count).sum();
        StringBuilder sb = new StringBuilder("共 ").append(total).append(" 处命中，分布在 ").append(files.size())
                .append(" 个文件（按命中数降序）");
        if (r.truncated()) sb.append(" (more files available)");
        for (Search.FileHit f : files) sb.append('\n').append(root.resolve(f.file())).append(" = ").append(f.count());
        sb.append(notes(r, limit, false));
        return ToolOutput.ok(pattern, sb.toString()).withMeta("files", files.size()).withMeta("matches", total);
    }

    private String emptyTail(Search.GrepResult r) {
        // 命中全被密钥策略吃掉时不能说"这是真没有"，否则模型会放弃找配置。
        if (r.secretFiltered() > 0) return ToolPrompts.SEARCH_SECRET_FILTERED + timeoutTail(r);
        return ToolPrompts.SEARCH_NO_MATCH + timeoutTail(r);
    }

    private String timeoutTail(Search.GrepResult r) {
        return (r.timedOut() ? String.format(ToolPrompts.SEARCH_TIMEOUT_NOTE,
                ToolDefaults.DEF_SEARCH_TIMEOUT_MS / 1000) : "") + (r.partial() ? ToolPrompts.SEARCH_PARTIAL_NOTE : "");
    }

    private String notes(Search.GrepResult r, int limit, boolean contextual) {
        StringBuilder sb = new StringBuilder();
        if (r.truncated()) {
            sb.append(String.format(contextual ? ToolPrompts.SEARCH_TRUNCATED_CTX_TMPL : ToolPrompts.SEARCH_TRUNCATED_TMPL,
                    limit, ToolDefaults.DEF_SEARCH_LIMIT_MAX));
        }
        if (r.timedOut())
            sb.append(String.format(ToolPrompts.SEARCH_TIMEOUT_NOTE, ToolDefaults.DEF_SEARCH_TIMEOUT_MS / 1000));
        else if (r.partial()) sb.append(ToolPrompts.SEARCH_PARTIAL_NOTE);
        return sb.toString();
    }
}
