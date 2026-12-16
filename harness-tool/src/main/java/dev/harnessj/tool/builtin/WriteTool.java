package dev.harnessj.tool.builtin;

import dev.harnessj.common.ToolNames;
import dev.harnessj.common.prompts.ToolPrompts;
import dev.harnessj.schema.ToolDefinition;
import dev.harnessj.tool.BaseTool;
import dev.harnessj.tool.ToolOutput;

import java.nio.file.Path;

/**
 * write_file：新建或整体重写。自动建父目录(0755)、文件 0644。[JC F-06]
 * 局部修改必须走 edit_file（全量重写大文件耗 token 且易丢内容）。
 *
 * <p>并发语义：write 的契约就是「整体覆盖」，所以<b>不做</b>陈旧拒绝（拦它反而违背工具语义），
 * 但与 edit 共用同一把 per-path 锁 + 同一套原子写，避免出现
 * 「A 正在 truncate、B 同时 readString 读到半截」这种把文件写坏的中间态。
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
        final String sid = ctx.sessionId();
        try {
            FileStates.LockResult<Boolean> lr = FileStates.withPathLock(ctx.ctx(), sid, resolved, () -> {
                FileStates.writeAtomicUtf8(resolved, content);
                FileStates.markChanged(sid, resolved, content);
                return Boolean.TRUE;
            });
            if (lr.busy()) return ToolOutput.error(FileStates.busyText(resolved, lr.waitedMs()));
        } catch (InterruptedException gone) {
            // 等锁期间 run 被停止：如实说明，别让它看起来像一次可以重试的失败
            return ToolOutput.error(ToolPrompts.WRITE_CANCELLED);
        }
        return ToolOutput.ok(String.format(ToolPrompts.WRITE_OK_TMPL, resolved, content.length()));
    }
}
