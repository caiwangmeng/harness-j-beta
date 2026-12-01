package dev.harnessj.tool.builtin;

import dev.harnessj.common.ToolNames;
import dev.harnessj.common.prompts.ToolPrompts;
import dev.harnessj.schema.ToolDefinition;
import dev.harnessj.tool.BaseTool;
import dev.harnessj.tool.ToolOutput;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * write_file：新建或整体重写。自动建父目录(0755)、文件 0644。[JC F-06]
 * 局部修改必须走 edit_file（全量重写大文件耗 token 且易丢内容）。
 */
public final class WriteTool implements BaseTool {

    @Override
    public String name() {
        return ToolNames.WRITE_FILE;
    }

    @Override
    public String permissionKey() {
        return "edit";
    }

    @Override
    public ToolDefinition definition() {
        return new ToolDefinition(name(), ToolPrompts.WRITE_DESCRIPTION, ToolPrompts.WRITE_SCHEMA);
    }

    @Override
    public ToolOutput execute(Context ctx) throws Exception {
        Path resolved = Paths.resolveIn(ctx.workDir(), ctx.str("path", null));
        if (resolved == null) return ToolOutput.error(ToolPrompts.WRITE_MISSING_PATH);
        String content = ctx.str("content", "");
        if (resolved.getParent() != null) Files.createDirectories(resolved.getParent());
        // 原子写：临时文件 + rename。[JC F-06 演进落地]
        Path tmp = resolved.resolveSibling(resolved.getFileName() + ".tmp." + System.nanoTime());
        Files.writeString(tmp, content, StandardCharsets.UTF_8);
        Files.move(tmp, resolved, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        FileStates.markChanged(resolved, content);
        return ToolOutput.ok(String.format(ToolPrompts.WRITE_OK_TMPL, resolved, content.length()));
    }
}
