package dev.harnessj.tool;

import dev.harnessj.common.ToolDefaults;
import dev.harnessj.common.prompts.ToolPrompts;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 统一输出截断（F-27）。默认 head 保留，超长落盘给完整文件路径 + 指引。[OC tool/truncate.ts][详细设计 §5.6]
 * 由 ToolRegistry 在所有工具执行后统一应用（bash 例外自带 tail 截断）。
 */
public final class Truncate {

    public static final int MAX_LINES = ToolDefaults.DEF_TRUNCATE_MAX_LINES;
    public static final int MAX_BYTES = ToolDefaults.DEF_TRUNCATE_MAX_BYTES;
    private final Path storeDir;

    public Truncate(Path dataDir) {
        this.storeDir = dataDir.resolve(ToolDefaults.DEF_OUTPUT_STORE_DIR);
        try {
            Files.createDirectories(storeDir);
        } catch (IOException ignored) {
        }
    }

    private static int countLines(String s) {
        int c = 1;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == '\n') c++;
        return c;
    }

    /**
     * 返回 [可能截断的] 文本 + 是否截断。完整输出落盘时把路径写进提示语。
     */
    public Result apply(String toolId, String text, Direction dir) {
        if (text == null) return new Result("", false, null);
        if (text.length() <= MAX_BYTES && countLines(text) <= MAX_LINES) {
            return new Result(text, false, null);
        }
        String full = null;
        try {
            Path f = storeDir.resolve(toolId + "-" + System.nanoTime());
            Files.writeString(f, text, StandardCharsets.UTF_8);
            full = f.toString();
        } catch (IOException ignored) {
        }
        String[] lines = text.split("\n", -1);
        StringBuilder sb = new StringBuilder();
        if (dir == Direction.HEAD) {
            int n = 0;
            int bytes = 0;
            for (String ln : lines) {
                if (n >= MAX_LINES || bytes + ln.length() > MAX_BYTES) break;
                sb.append(ln).append('\n');
                bytes += ln.length() + 1;
                n++;
            }
            sb.append(String.format(ToolPrompts.TRUNCATE_HEAD_MARK, lines.length - n));
        } else {
            // 尾部保留：日志价值在结尾错误。[OC shell.ts:439-450]
            int start = Math.max(0, lines.length - MAX_LINES);
            int end = Math.min(lines.length, start + MAX_LINES);
            sb.append(String.join("\n", java.util.Arrays.copyOfRange(lines, start, end)));
        }
        if (full != null) {
            sb.append(String.format(ToolPrompts.TRUNCATE_SAVED_TO, full));
        }
        return new Result(sb.toString(), true, full);
    }

    public enum Direction {HEAD, TAIL}

    public record Result(String text, boolean truncated, String fullPath) {
    }
}
