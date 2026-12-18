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
 * glob：按文件名模式找文件。[OC tool/glob.ts][详细设计 §5.4]
 *
 * <p>存在的意义就是把"找文件"从 bash 里捞出来：find 会把整棵树扫完才吐结果，只能等 shell 超时；
 * 这里是读够 limit 就结束（rg 子进程被立即销毁 / walk 直接 TERMINATE），体量无关。
 */
public final class GlobTool implements BaseTool {

    @Override
    public String name() {
        return ToolNames.GLOB;
    }

    @Override
    public String permissionKey() {
        return ToolNames.GLOB;
    }

    @Override
    public boolean readOnly() {
        return true;
    }

    @Override
    public ToolDefinition definition() {
        return new ToolDefinition(name(), ToolPrompts.GLOB_DESCRIPTION, ToolPrompts.GLOB_SCHEMA);
    }

    @Override
    public ToolOutput execute(Context ctx) {
        String pattern = ctx.str("pattern", null);
        if (pattern == null || pattern.isBlank()) return ToolOutput.error(ToolPrompts.SEARCH_MISSING_PATTERN);
        Path raw = Paths.resolveIn(ctx.workDir(), ctx.str("path", null));
        Path root = (raw == null ? ctx.workDir() : raw).toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            return ToolOutput.error(Files.exists(root)
                    ? String.format(ToolPrompts.SEARCH_GLOB_PATH_NOT_DIR, root)
                    : String.format(ToolPrompts.SEARCH_BAD_PATH, root));
        }

        int limit = Search.resolveLimit(ctx.integer("limit", 0), ToolDefaults.DEF_SEARCH_GLOB_LIMIT, 0);
        Search.GlobResult r = Search.glob(ctx.ctx(), root, pattern, limit, ToolDefaults.DEF_SEARCH_TIMEOUT_MS);
        if (r.error() != null) {
            return ToolOutput.error(r.cancelled() ? ToolPrompts.SEARCH_CANCELLED : r.error());
        }
        List<String> files = r.files();
        if (files.isEmpty()) {
            String tail = r.timedOut() ? String.format(ToolPrompts.SEARCH_TIMEOUT_NOTE,
                    ToolDefaults.DEF_SEARCH_TIMEOUT_MS / 1000) : "";
            ToolOutput out = r.truncated() || r.partial()
                    ? ToolOutput.error(ToolPrompts.SEARCH_NO_MATCH + tail)
                    : ToolOutput.ok(pattern, ToolPrompts.SEARCH_NO_MATCH + tail);
            return out.withMeta("count", 0).withMeta("timedOut", r.timedOut());
        }

        StringBuilder sb = new StringBuilder();
        for (String rel : files) sb.append(root.resolve(rel)).append('\n');
        if (r.truncated())
            sb.append(String.format(ToolPrompts.SEARCH_TRUNCATED_TMPL, limit, ToolDefaults.DEF_SEARCH_LIMIT_MAX));
        if (r.timedOut())
            sb.append(String.format(ToolPrompts.SEARCH_TIMEOUT_NOTE, ToolDefaults.DEF_SEARCH_TIMEOUT_MS / 1000));
        else if (r.partial()) sb.append(ToolPrompts.SEARCH_PARTIAL_NOTE);

        return ToolOutput.ok(root.getFileName() == null ? pattern : root.getFileName() + " :: " + pattern,
                        sb.toString())
                .withMeta("count", files.size()).withMeta("limit", limit)
                .withMeta("truncated", r.truncated());
    }
}
