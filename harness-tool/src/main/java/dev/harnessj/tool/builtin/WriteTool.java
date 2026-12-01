package dev.harnessj.tool.builtin;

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
        return "write_file";
    }

    @Override
    public String permissionKey() {
        return "edit";
    }

    @Override
    public ToolDefinition definition() {
        String schema = """
                {"type":"object","properties":{
                  "path":{"type":"string"},
                  "content":{"type":"string","description":"完整文件内容"}},
                 "required":["path","content"]}""";
        return new ToolDefinition("write_file", "创建或整体覆盖写入文件。局部改动请用 edit_file。", schema);
    }

    @Override
    public ToolOutput execute(Context ctx) throws Exception {
        Path resolved = Paths.resolveIn(ctx.workDir(), ctx.str("path", null));
        if (resolved == null) return ToolOutput.error("缺少 path 参数");
        String content = ctx.str("content", "");
        if (resolved.getParent() != null) Files.createDirectories(resolved.getParent());
        // 原子写：临时文件 + rename。[JC F-06 演进落地]
        Path tmp = resolved.resolveSibling(resolved.getFileName() + ".tmp." + System.nanoTime());
        Files.writeString(tmp, content, StandardCharsets.UTF_8);
        Files.move(tmp, resolved, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        FileStates.markChanged(resolved, content);
        return ToolOutput.ok("已写入 " + resolved + " (" + content.length() + " 字符)");
    }
}
