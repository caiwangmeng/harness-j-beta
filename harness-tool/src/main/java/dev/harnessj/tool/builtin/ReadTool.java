package dev.harnessj.tool.builtin;

import dev.harnessj.common.ToolDefaults;
import dev.harnessj.common.prompts.ToolPrompts;
import dev.harnessj.schema.ToolDefinition;
import dev.harnessj.tool.BaseTool;
import dev.harnessj.tool.ToolOutput;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * read_file：带行号窗口视图（SWE-agent ACI 原则：行号显著降编辑错误率）。[OC read.ts][SWE][详细设计 §5.1]
 * 三重截断：默认 2000 行 / 单行 2000 字符 / 总量 50KB。
 */
public final class ReadTool implements BaseTool {

    static final int DEFAULT_LIMIT = ToolDefaults.DEF_READ_DEFAULT_LIMIT;
    static final int MAX_LINE_LENGTH = ToolDefaults.DEF_READ_MAX_LINE_LENGTH;
    static final int MAX_BYTES = ToolDefaults.DEF_READ_MAX_BYTES;
    /**
     * 工作区外目录的列举上限（家目录/根目录整列一次能灌进 5.9KB 噪音）。
     */
    static final int OUTSIDE_DIR_LIMIT = ToolDefaults.DEF_READ_OUTSIDE_DIR_LIMIT;

    private static ToolOutput ok(StringBuilder sb, Path resolved) {
        return ToolOutput.ok(resolved.getFileName().toString(), sb.toString());
    }

    /**
     * 工作区外目录（家目录/绝对路径）默认只列前 40 项：全量 ls 家目录曾一次灌进 5.9KB 噪音。
     */
    private static ToolOutput listDir(Path dir, Path workDir) throws IOException {
        boolean outside = workDir == null || !dir.toAbsolutePath().startsWith(workDir.toAbsolutePath());
        int cap = outside ? OUTSIDE_DIR_LIMIT : ToolDefaults.DEF_READ_INSIDE_DIR_LIMIT;
        List<String> entries = new ArrayList<>();
        int[] total = {0};
        try (Stream<Path> s = Files.list(dir)) {
            s.sorted(Comparator.comparing(p -> p.getFileName().toString())).forEach(p -> {
                total[0]++;
                if (entries.size() < cap) entries.add(p.getFileName() + (Files.isDirectory(p) ? "/" : ""));
            });
        }
        String body = String.join("\n", entries);
        if (total[0] > entries.size()) {
            body += String.format(ToolPrompts.READ_DIR_CAP_TMPL, total[0], entries.size(),
                    outside ? ToolPrompts.READ_DIR_OUTSIDE_MARK : "");
        }
        return ToolOutput.ok(dir.getFileName() + ToolPrompts.READ_DIR_SUFFIX, body);
    }

    private static boolean looksBinary(byte[] buf, int len) {
        int nonPrint = 0;
        for (int i = 0; i < len; i++) {
            if (buf[i] == 0) return true;
            int b = buf[i] & 0xff;
            if (b < 9 || (b > 13 && b < 32)) nonPrint++;
        }
        return len > 0 && (double) nonPrint / len > ToolDefaults.DEF_BINARY_NONPRINTABLE_RATIO;
    }

    /**
     * 同目录编辑距离/前缀提示 3 候选。[OC read.ts:76-99]
     */
    private static String suggestNearby(Path workDir, Path target) {
        try {
            Path parent = target.getParent();
            if (parent == null || !Files.isDirectory(parent)) return "";
            String name = target.getFileName().toString().toLowerCase();
            List<String> cands = new ArrayList<>();
            try (Stream<Path> s = Files.list(parent)) {
                s.map(p -> p.getFileName().toString())
                        .filter(n -> n.toLowerCase().startsWith(name.substring(0, Math.min(ToolDefaults.DEF_SUGGEST_PREFIX_LEN, name.length()))))
                        .limit(ToolDefaults.DEF_SUGGEST_MAX).forEach(cands::add);
            }
            return cands.isEmpty() ? "" : ToolPrompts.READ_SUGGEST_HINT + String.join(", ", cands) + ToolPrompts.READ_SUGGEST_SUFFIX;
        } catch (IOException e) {
            return "";
        }
    }

    @Override
    public String name() {
        return "read_file";
    }

    @Override
    public String permissionKey() {
        return "read";
    }

    @Override
    public boolean readOnly() {
        return true;
    }

    @Override
    public ToolDefinition definition() {
        return new ToolDefinition(name(), ToolPrompts.READ_DESCRIPTION, ToolPrompts.READ_SCHEMA);
    }

    @Override
    public ToolOutput execute(Context ctx) throws Exception {
        Path resolved = Paths.resolveIn(ctx.workDir(), ctx.str("path", null));
        if (resolved == null) return ToolOutput.error(ToolPrompts.READ_MISSING_PATH);
        if (!Files.exists(resolved)) {
            return ToolOutput.error(ToolPrompts.READ_FILE_NOT_FOUND_PREFIX + resolved + suggestNearby(ctx.workDir(), resolved));
        }
        if (Files.isDirectory(resolved)) {
            return listDir(resolved, ctx.workDir());
        }
        byte[] head = new byte[ToolDefaults.DEF_READ_SNIFF_BYTES];
        int read;
        try (var in = Files.newInputStream(resolved)) {
            read = in.read(head);
        }
        if (read > 0 && looksBinary(head, read)) {
            return ToolOutput.error(ToolPrompts.READ_BINARY + resolved.getFileName());
        }
        int offset = Math.max(1, ctx.integer("offset", 1));
        int limit = ctx.integer("limit", DEFAULT_LIMIT);

        // 一次读全文：raw 用于登记 CAS 基准（必须与 EditTool 的 Files.readString 同一口径，
        // 否则 hash 永远对不上，闸门会 100% 误判 stale），行视图再从 raw 切。
        String raw = Files.readString(resolved, StandardCharsets.UTF_8);
        // 登记「本会话读过此文件」的基准摘要。原实现里 recordRead 从没被调用过，
        // 导致 EditTool 的 CAS 分支恒假 —— 多会话并发写同一文件是静默覆盖而非报错。
        FileStates.recordRead(ctx.sessionId(), resolved, raw);
        List<String> lines = FileStates.linesOf(raw);
        int total = lines.size();
        StringBuilder sb = new StringBuilder();
        int bytes = 0;
        int shown = 0;
        int start = offset - 1;
        for (int i = start; i < total && shown < limit; i++, shown++) {
            String ln = lines.get(i);
            if (ln.length() > MAX_LINE_LENGTH) {
                ln = ln.substring(0, MAX_LINE_LENGTH) + ToolPrompts.READ_LINE_TRUNCATED_SUFFIX;
            }
            String outLine = (i + 1) + ": " + ln;
            if (bytes + outLine.length() > MAX_BYTES) {
                sb.append(ToolPrompts.READ_OUTPUT_CAPPED).append(offset).append("-").append(i)
                        .append(ToolPrompts.READ_USE_OFFSET_CONTINUE).append(i + 1).append(ToolPrompts.READ_TO_CONTINUE);
                return ok(sb, resolved);
            }
            sb.append(outLine).append('\n');
            bytes += outLine.length() + 1;
        }
        if (start + shown < total) {
            sb.append(ToolPrompts.READ_SHOWING_LINES).append(offset).append("-").append(start + shown).append(" of ").append(total)
                    .append(ToolPrompts.READ_USE_OFFSET_CONTINUE).append(start + shown + 1).append(ToolPrompts.READ_TO_CONTINUE);
        }
        return ok(sb, resolved);
    }
}
