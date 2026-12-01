package dev.harnessj.tool.builtin;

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

    static final int DEFAULT_LIMIT = 2000;
    static final int MAX_LINE_LENGTH = 2000;
    static final int MAX_BYTES = 50 * 1024;
    /**
     * 工作区外目录的列举上限（家目录/根目录整列一次能灌进 5.9KB 噪音）。
     */
    static final int OUTSIDE_DIR_LIMIT = 40;

    private static ToolOutput ok(StringBuilder sb, Path resolved) {
        return ToolOutput.ok(resolved.getFileName().toString(), sb.toString());
    }

    /**
     * 工作区外目录（家目录/绝对路径）默认只列前 40 项：全量 ls 家目录曾一次灌进 5.9KB 噪音。
     */
    private static ToolOutput listDir(Path dir, Path workDir) throws IOException {
        boolean outside = workDir == null || !dir.toAbsolutePath().startsWith(workDir.toAbsolutePath());
        int cap = outside ? OUTSIDE_DIR_LIMIT : 500;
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
            body += "\n\n(共 " + total[0] + " 项，仅列前 " + entries.size() + " 项"
                    + (outside ? "：该目录在工作区外" : "")
                    + "。要精确找文件请用 bash `ls <dir> | grep <关键词>` 或 `find <dir> -maxdepth 2 -name '<glob>'`，别整目录读。)";
        }
        return ToolOutput.ok(dir.getFileName() + "/ (directory)", body);
    }

    private static boolean looksBinary(byte[] buf, int len) {
        int nonPrint = 0;
        for (int i = 0; i < len; i++) {
            if (buf[i] == 0) return true;
            int b = buf[i] & 0xff;
            if (b < 9 || (b > 13 && b < 32)) nonPrint++;
        }
        return len > 0 && (double) nonPrint / len > 0.30;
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
                        .filter(n -> n.toLowerCase().startsWith(name.substring(0, Math.min(3, name.length()))))
                        .limit(3).forEach(cands::add);
            }
            return cands.isEmpty() ? "" : "\n[提示] 你是想找: " + String.join(", ", cands) + " ?";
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
        String schema = """
                {"type":"object","properties":{
                  "path":{"type":"string","description":"相对工作区或绝对路径"},
                  "offset":{"type":"integer","description":"起始行，1-indexed，默认 1"},
                  "limit":{"type":"integer","description":"读取行数，默认 2000"}},
                 "required":["path"]}""";
        return new ToolDefinition("read_file", "读取文本文件（带行号 N: 前缀）。截断时用 offset 续读。勿凭空猜路径。", schema);
    }

    @Override
    public ToolOutput execute(Context ctx) throws Exception {
        Path resolved = Paths.resolveIn(ctx.workDir(), ctx.str("path", null));
        if (resolved == null) return ToolOutput.error("缺少 path 参数");
        if (!Files.exists(resolved)) {
            return ToolOutput.error("文件不存在 (ERR_FILE_NOT_FOUND): " + resolved + suggestNearby(ctx.workDir(), resolved));
        }
        if (Files.isDirectory(resolved)) {
            return listDir(resolved, ctx.workDir());
        }
        byte[] head = new byte[4096];
        int read;
        try (var in = Files.newInputStream(resolved)) {
            read = in.read(head);
        }
        if (read > 0 && looksBinary(head, read)) {
            return ToolOutput.error("二进制文件，无法作为文本读取: " + resolved.getFileName());
        }
        int offset = Math.max(1, ctx.integer("offset", 1));
        int limit = ctx.integer("limit", DEFAULT_LIMIT);

        List<String> lines = Files.readAllLines(resolved, StandardCharsets.UTF_8);
        int total = lines.size();
        StringBuilder sb = new StringBuilder();
        int bytes = 0;
        int shown = 0;
        int start = offset - 1;
        for (int i = start; i < total && shown < limit; i++, shown++) {
            String ln = lines.get(i);
            if (ln.length() > MAX_LINE_LENGTH) {
                ln = ln.substring(0, MAX_LINE_LENGTH) + "... (line truncated to 2000 chars)";
            }
            String outLine = (i + 1) + ": " + ln;
            if (bytes + outLine.length() > MAX_BYTES) {
                sb.append("\n(Output capped at 50 KB. Showing lines ").append(offset).append("-").append(i)
                        .append(". Use offset=").append(i + 1).append(" to continue.)");
                return ok(sb, resolved);
            }
            sb.append(outLine).append('\n');
            bytes += outLine.length() + 1;
        }
        if (start + shown < total) {
            sb.append("\n(Showing lines ").append(offset).append("-").append(start + shown).append(" of ").append(total)
                    .append(". Use offset=").append(start + shown + 1).append(" to continue.)");
        }
        return ok(sb, resolved);
    }
}
