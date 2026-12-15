package dev.harnessj.tool.builtin;

import dev.harnessj.common.ToolDefaults;
import dev.harnessj.common.ToolNames;
import dev.harnessj.common.prompts.ToolPrompts;
import dev.harnessj.schema.ToolDefinition;
import dev.harnessj.tool.BaseTool;
import dev.harnessj.tool.ToolOutput;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * grep：按正则搜文件内容，结果按文件分组。[OC tool/grep.ts][详细设计 §5.4]
 *
 * <p>与 glob 同一条铁律：凑够 limit 条命中立刻收工并销毁 rg 子进程，绝不等全盘扫完。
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
        Path root = dir ? target : target.getParent();
        String file = dir ? null : target.getFileName().toString();

        Search.GrepResult r = Search.grep(ctx.ctx(), root, pattern, ctx.str("include", null), file,
                ToolDefaults.DEF_SEARCH_GREP_LIMIT, ToolDefaults.DEF_SEARCH_TIMEOUT_MS);
        if (r.error() != null) {
            return ToolOutput.error(r.cancelled() ? ToolPrompts.SEARCH_CANCELLED : r.error());
        }
        List<Search.Match> hits = r.matches();
        if (hits.isEmpty()) {
            String tail = r.timedOut() ? String.format(ToolPrompts.SEARCH_TIMEOUT_NOTE,
                    ToolDefaults.DEF_SEARCH_TIMEOUT_MS / 1000) : "";
            return ToolOutput.ok(pattern, ToolPrompts.SEARCH_NO_MATCH + tail);
        }

        StringBuilder sb = new StringBuilder(ToolPrompts.GREP_FOUND_PREFIX).append(hits.size())
                .append(ToolPrompts.GREP_MATCHES_WORD);
        if (r.truncated()) sb.append(" (more matches available)");
        String current = "";
        for (Search.Match m : hits) {
            String abs = root.resolve(m.file()).toString();
            if (!abs.equals(current)) {
                if (!current.isEmpty()) sb.append('\n');
                current = abs;
                sb.append('\n').append(abs).append(ToolPrompts.GREP_FILE_SUFFIX);
            }
            sb.append('\n').append(ToolPrompts.GREP_LINE_PREFIX).append(m.line())
                    .append(": ").append(m.text());
        }
        if (r.truncated())
            sb.append(String.format(ToolPrompts.SEARCH_TRUNCATED_TMPL, ToolDefaults.DEF_SEARCH_GREP_LIMIT));
        if (r.timedOut())
            sb.append(String.format(ToolPrompts.SEARCH_TIMEOUT_NOTE, ToolDefaults.DEF_SEARCH_TIMEOUT_MS / 1000));
        else if (r.partial()) sb.append(ToolPrompts.SEARCH_PARTIAL_NOTE);

        return ToolOutput.ok(pattern, sb.toString())
                .withMeta("matches", hits.size())
                .withMeta("truncated", r.truncated());
    }
}
