package dev.harnessj.tool.builtin;

import dev.harnessj.common.ToolDefaults;
import dev.harnessj.common.prompts.ToolPrompts;
import dev.harnessj.schema.ToolDefinition;
import dev.harnessj.tool.BaseTool;
import dev.harnessj.tool.ToolOutput;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * read_file：带行号窗口视图（SWE-agent ACI 原则：行号显著降编辑错误率）。[OC read.ts][SWE][详细设计 §5.1]
 *
 * <p>三重截断：默认 {@value #DEFAULT_LIMIT} 行 / 单行 {@value #MAX_LINE_LENGTH} 字符 / 单次总量
 * {@value #MAX_BYTES} <b>字符</b>（计量走 {@code String.length()}，非 UTF-8 字节，故文案说「K chars」；
 * 全中文文件实测 51265 chars ≈ 150367 UTF-8 bytes，约 3×）。
 *
 * <p>截断策略对齐业界共识（详见 {@code 文档/历史迭代/20261224_read_file截断与编码-业界实践与整改.md}）：
 * <b>该截，但必须「可恢复 + 自描述」</b>——每处截断都说明「截了多少 / 从哪续读」，严禁 silent
 * truncation；单行截断落在 code point 边界，绝不切裂代理对。
 *
 * <p>两条读路：{@code ≤ FULL_LOAD_BYTES} 走「整读 + 登记 CAS 基准」（绝大多数源码，保住防陈旧写闸门）；
 * 更大的走流式窗口——不再为了取 5 行把十万行 String 全建进堆。
 */
public final class ReadTool implements BaseTool {

    static final int DEFAULT_LIMIT = ToolDefaults.DEF_READ_DEFAULT_LIMIT;
    static final int MAX_LINE_LENGTH = ToolDefaults.DEF_READ_MAX_LINE_LENGTH;
    static final int MAX_BYTES = ToolDefaults.DEF_READ_MAX_BYTES;
    /** limit 硬上限：模型传天文数字时不至于先把 StringBuilder 撑爆再靠总量闸兜底。 */
    static final int MAX_LIMIT = ToolDefaults.DEF_READ_MAX_LIMIT;
    static final long FULL_LOAD_BYTES = ToolDefaults.DEF_READ_FULL_LOAD_BYTES;
    static final long MAX_FILE_BYTES = ToolDefaults.DEF_READ_MAX_FILE_BYTES;
    /** UTF-8 BOM：仅在行号视图里剥除，CAS 基准仍按含 BOM 的全文登记（口径须与 EditTool 一致）。 */
    static final String BOM = "\uFEFF";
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

    /** 严格 UTF-8 解码器：非法字节序列直接报错，不静默替换成 U+FFFD 骗模型。 */
    private static CharsetDecoder strictUtf8() {
        return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
    }

    /** 最多读 cap 字节；返回长度 == cap 说明文件比 cap 还大（或不是普通文件，如 /dev/zero）。 */
    private static byte[] readUpTo(Path p, long cap) throws IOException {
        try (InputStream in = Files.newInputStream(p)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream((int) Math.min(cap, 1 << 16));
            byte[] chunk = new byte[8192];
            int n;
            while (bos.size() < cap && (n = in.read(chunk)) > 0) {
                bos.write(chunk, 0, (int) Math.min(n, cap - bos.size()));
            }
            return bos.toByteArray();
        }
    }

    /**
     * 把「从 offset 开始的行」渲染成带行号的窗口视图，末尾附截断自描述。
     *
     * <p>两条读路共用此渲染器，杜绝历史上「熔断分支与行数分支文案分叉」的隐患；两个分支都落在
     * 「已显示的最后一行 1-based + 从下一行续读」这一种口径上。
     *
     * @param from   从第 offset 行起的行内容（长度可小于 limit，表示已到 EOF）
     * @param offset 起始行号（1-based）
     * @param total  文件真实总行数（用于自描述；大文件也扫到 EOF 以求准）
     */
    private static void render(List<String> from, int offset, int limit, int total, StringBuilder sb) {
        int used = 0;
        int shown = 0;
        for (int k = 0; k < from.size() && shown < limit; k++, shown++) {
            int lineNo = offset + k;
            String ln = from.get(k);
            if (ln.length() > MAX_LINE_LENGTH) {
                int orig = ln.length();
                // clipAtCp 可能因避开代理对少留 1 个字符，后缀报「实际保留数 of 原始数」，不谎报。
                String clip = FileStates.clipAtCp(ln, MAX_LINE_LENGTH);
                ln = clip + String.format(ToolPrompts.READ_LINE_TRUNCATED_SUFFIX, clip.length(), orig);
            }
            String outLine = lineNo + ": " + ln;
            // 总量闸：本行放不下就不显示。已显示 offset..lineNo-1，续读从 lineNo。
            if (used + outLine.length() > MAX_BYTES) {
                sb.append(String.format(ToolPrompts.READ_OUTPUT_CAPPED, MAX_BYTES / 1024))
                        .append(offset).append("-").append(lineNo - 1)
                        .append(ToolPrompts.READ_USE_OFFSET_CONTINUE).append(lineNo)
                        .append(ToolPrompts.READ_TO_CONTINUE);
                return;
            }
            sb.append(outLine).append('\n');
            used += outLine.length() + 1;
        }
        if (offset + shown - 1 < total) {
            sb.append(ToolPrompts.READ_SHOWING_LINES).append(offset).append("-").append(offset + shown - 1)
                    .append(" of ").append(total)
                    .append(ToolPrompts.READ_USE_OFFSET_CONTINUE).append(offset + shown)
                    .append(ToolPrompts.READ_TO_CONTINUE);
        }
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

    /** 流式取窗口的产物。 */
    private record Window(List<String> lines, int total, long scanned, Kind kind) {
    }

    private enum Kind {OK, BINARY, NOT_UTF8, TOO_LARGE}

    /**
     * 大文件流式取窗口：内存只留约 {@code limit} 行（再受字符预算二次收口），行数扫到 EOF，
     * 这样 {@code Showing lines A-B of N} 仍可自描述。
     *
     * <p>体积硬闸按计数字节流的<b>实际读数</b>判定，而不是 {@code Files.size()}——后者对 /dev/zero
     * 这类特殊文件报 0，光看 size 会一路读到头。
     *
     * <p>刻意<b>不</b>登记 CAS 基准：没读全文就算不出与 EditTool 同口径的 hash；{@code wasRead}
     * 为假时 edit 跳过陈旧判定（FileStates 既定的「宁可漏判不误伤」方向），不会误伤。
     */
    private static Window streamWindow(Path p, int offset, int limit) throws IOException {
        List<String> win = new ArrayList<>();
        // 先嗅头部再解码：二进制常同时是非法 UTF-8，顺序颠倒会把它误报成「编码问题」。
        byte[] head = new byte[ToolDefaults.DEF_READ_SNIFF_BYTES];
        int headLen;
        try (InputStream in = Files.newInputStream(p)) {
            headLen = in.read(head);
        }
        if (headLen > 0 && looksBinary(head, headLen)) {
            return new Window(win, 0, headLen, Kind.BINARY);
        }

        int total = 0;
        long used = 0;
        long scanned = headLen;
        try (CountingIn counter = new CountingIn(Files.newInputStream(p), headLen);
             BufferedReader br = new BufferedReader(new InputStreamReader(counter, strictUtf8()))) {
            String ln;
            while ((ln = br.readLine()) != null) {
                total++;
                // 收集预算刻意放宽到 2×MAX_BYTES：让 render 里的总量闸先触发，
                // 这样大/小两条路径输出的都是同一句「Output capped at 50K chars」，而不是含糊的收口。
                if (total >= offset && win.size() < limit && used < 2L * MAX_BYTES) {
                    win.add(ln);
                    used += ln.length() + 16;   // +16 预留 "N: " 前缀与截断后缀的余量
                }
                scanned = counter.bytesRead();
                if (scanned > MAX_FILE_BYTES) {
                    return new Window(win, total, scanned, Kind.TOO_LARGE);
                }
            }
        } catch (CharacterCodingException malformed) {
            return new Window(win, total, scanned, Kind.NOT_UTF8);
        }
        return new Window(win, total, scanned, Kind.OK);
    }

    /** 计数字节流：供体积硬闸使用；base 是嗅探阶段已读掉的字节数。 */
    private static final class CountingIn extends FilterInputStream {
        private long count;

        CountingIn(InputStream in, long base) {
            super(in);
            this.count = base;
        }

        long bytesRead() {
            return count;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            if (n > 0) count += n;
            return n;
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0) count++;
            return b;
        }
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
        int offset = Math.max(1, ctx.integer("offset", 1));
        // clamp：下限 1（否则循环直接不进、只给空壳）；上限 MAX_LIMIT（防 StringBuilder 撑爆）。
        int limit = Math.min(Math.max(1, ctx.integer("limit", DEFAULT_LIMIT)), MAX_LIMIT);

        // 试探读：没读满 FULL_LOAD_BYTES+1 即为小文件，走原口径（保住 CAS 基准）。
        byte[] buf = readUpTo(resolved, FULL_LOAD_BYTES + 1);
        if (buf.length > FULL_LOAD_BYTES) {
            return readLarge(resolved, offset, limit);
        }

        int sniff = Math.min(buf.length, ToolDefaults.DEF_READ_SNIFF_BYTES);
        if (sniff > 0 && looksBinary(buf, sniff)) {
            return ToolOutput.error(ToolPrompts.READ_BINARY + resolved.getFileName());
        }
        // 一次「严格解码」同时完成 UTF-8 校验与转换。GBK/Big5/latin-1 文本的控制字符占比实测≈0，
        // looksBinary 根本拦不住；原实现到 Files.readString(UTF_8) 才抛 MalformedInputException，
        // 被 registry 兜底成「工具执行异常: Input length = 1」——模型看不懂也无从知道该转码。
        String text;
        try {
            text = strictUtf8().decode(ByteBuffer.wrap(buf)).toString();
        } catch (CharacterCodingException notUtf8) {
            return ToolOutput.error(String.format(ToolPrompts.READ_NOT_UTF8, resolved.getFileName(), resolved));
        }
        // 登记 CAS 基准。必须与 EditTool.applyEdit 的 Files.readString 同一口径——都按【含 BOM 的全文】
        // 算 hash；传剥了 BOM 的视图串会让带 BOM 文件 100% 误判 stale（对照实验见整改文档）。
        FileStates.recordRead(ctx.sessionId(), resolved, text);
        // 视图层才剥 BOM：否则首行混入 \uFEFF，模型据此构造 old_text 反而打不中。
        List<String> lines = FileStates.linesOf(text.startsWith(BOM) ? text.substring(1) : text);
        int total = lines.size();
        if (total > 0 && offset - 1 >= total) {
            return ok(new StringBuilder(String.format(ToolPrompts.READ_OFFSET_PAST_EOF, offset, total)), resolved);
        }
        StringBuilder sb = new StringBuilder();
        render(lines.subList(Math.min(offset - 1, total), total), offset, limit, total, sb);
        return ok(sb, resolved);
    }

    /** 大文件路径：流式窗口 + 编码/体积硬闸。 */
    private ToolOutput readLarge(Path resolved, int offset, int limit) throws IOException {
        Window w = streamWindow(resolved, offset, limit);
        switch (w.kind()) {
            case BINARY:
                return ToolOutput.error(ToolPrompts.READ_BINARY + resolved.getFileName());
            case NOT_UTF8:
                return ToolOutput.error(String.format(ToolPrompts.READ_NOT_UTF8, resolved.getFileName(), resolved));
            case TOO_LARGE:
                return ToolOutput.error(String.format(ToolPrompts.READ_TOO_LARGE, resolved.getFileName(),
                        w.scanned() / 1024 / 1024, MAX_FILE_BYTES / 1024 / 1024, resolved, resolved));
            default:
                break;
        }
        if (w.total() > 0 && offset - 1 >= w.total()) {
            return ok(new StringBuilder(String.format(ToolPrompts.READ_OFFSET_PAST_EOF, offset, w.total())), resolved);
        }
        StringBuilder sb = new StringBuilder();
        render(w.lines(), offset, limit, w.total(), sb);
        sb.append(String.format(ToolPrompts.READ_LARGE_FILE_NOTE, w.total(), FULL_LOAD_BYTES / 1024 / 1024));
        return ok(sb, resolved);
    }
}
