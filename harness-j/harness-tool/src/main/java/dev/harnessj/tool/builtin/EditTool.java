package dev.harnessj.tool.builtin;

import dev.harnessj.common.ToolNames;
import dev.harnessj.common.prompts.ToolPrompts;
import dev.harnessj.schema.ToolDefinition;
import dev.harnessj.tool.BaseTool;
import dev.harnessj.tool.ToolOutput;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * edit_file：多级模糊匹配，把容错做在工具底层吸收 LLM 缩进/换行幻觉。[JC F-07][详细设计 §5.2]
 *
 * <p>降级阶梯（责任链），任一环节匹配数 &gt;1 立即报错不盲替换（唯一性安全底线）：
 * L1 精确唯一 → L2 换行归一化(\r\n↔\n) → L3 Trim 首尾空白 → L4 逐行去缩进滑动窗口。
 * 另加 opencode 的 CAS 防陈旧写：写前比对磁盘与 read 时快照，不符 → ERR_STALE_CONTENT。
 */
public final class EditTool implements BaseTool {

    /**
     * 阶梯匹配。返回命中数与首个命中区间。
     */
    static MatchResult ladder(String content, String oldText) {
        // L1 精确
        int c = count(content, oldText);
        if (c >= 1) {
            int idx = content.indexOf(oldText);
            return new MatchResult(c, idx, oldText.length(), "L1", null, null);
        }
        // L2 换行归一化
        String cc = content.replace("\r\n", "\n").replace("\r", "\n");
        String oo = oldText.replace("\r\n", "\n").replace("\r", "\n");
        c = count(cc, oo);
        if (c >= 1) return new MatchResult(c, cc.indexOf(oo), oo.length(), "L2", cc, oo);
        // L3 Trim 首尾空白
        String t = oo.strip();
        c = count(cc, t);
        if (c >= 1) return new MatchResult(c, cc.indexOf(t), t.length(), "L3", cc, t);
        // L4 逐行去缩进滑动窗口
        return dedentWindow(cc, oo);
    }

    private static MatchResult dedentWindow(String content, String old) {
        String[] oldLines = splitLines(old);
        String[] conLines = splitLines(content);
        int hits = 0, firstStart = -1, firstEnd = -1;
        outer:
        for (int i = 0; i + oldLines.length <= conLines.length; i++) {
            for (int j = 0; j < oldLines.length; j++) {
                if (!conLines[i + j].strip().equals(oldLines[j].strip())) continue outer;
            }
            hits++;
            if (firstStart < 0) {
                firstStart = indexOfLine(content, i);
                firstEnd = indexOfLine(content, i + oldLines.length);
            }
        }
        int len = firstEnd > 0 ? firstEnd - firstStart : 0;
        return new MatchResult(hits, firstStart, len, "L4", null, null);
    }

    private static String[] splitLines(String s) {
        return s.split("\n", -1);
    }

    private static int indexOfLine(String content, int lineIdx) {
        int idx = 0;
        for (int l = 0; l < lineIdx; l++) {
            int nl = content.indexOf('\n', idx);
            if (nl < 0) return content.length();
            idx = nl + 1;
        }
        return idx;
    }

    private static int count(String hay, String needle) {
        if (needle.isEmpty()) return 0;
        int c = 0, i = 0;
        while ((i = hay.indexOf(needle, i)) != -1) {
            c++;
            i += needle.length();
        }
        return c;
    }

    @Override
    public String name() {
        return ToolNames.EDIT_FILE;
    }

    @Override
    public String permissionKey() {
        return "edit";
    }

    @Override
    public ToolDefinition definition() {
        return new ToolDefinition(name(), ToolPrompts.EDIT_DESCRIPTION, ToolPrompts.EDIT_SCHEMA);
    }

    @Override
    public ToolOutput execute(Context ctx) throws Exception {
        Path resolved = Paths.resolveIn(ctx.workDir(), ctx.str("path", null));
        if (resolved == null) return ToolOutput.error(ToolPrompts.EDIT_MISSING_PATH);
        String oldText = ctx.str("old_text", null);
        String newText = ctx.str("new_text", "");
        boolean all = ctx.bool("replace_all", false);
        if (oldText == null) return ToolOutput.error(ToolPrompts.EDIT_MISSING_OLD);
        if (!Files.exists(resolved))
            return ToolOutput.error(String.format(ToolPrompts.EDIT_FILE_NOT_FOUND, resolved));

        final String sid = ctx.sessionId();
        FileStates.LockResult<ToolOutput> lr;
        try {
            lr = FileStates.withPathLock(ctx.ctx(), sid, resolved,
                    () -> applyEdit(resolved, sid, oldText, newText, all));
        } catch (InterruptedException gone) {
            // 等锁期间用户点了停止：这不是错误，别把它伪装成 ERR_EDIT_BUSY 让模型再去"重试"
            return ToolOutput.error(ToolPrompts.EDIT_CANCELLED);
        }
        if (lr.busy()) return ToolOutput.error(FileStates.busyText(resolved, lr.waitedMs()));
        ToolOutput out = lr.value();
        // 真等过（>= 提示阈值）才在回执里留痕：常见毫秒级竞争不值得花 token
        if (!out.isError() && lr.waitedMs() >= dev.harnessj.common.ToolDefaults.DEF_EDIT_WAIT_NOTE_MS) {
            out = ToolOutput.ok(out.output() + String.format(ToolPrompts.EDIT_WAITED_NOTE, lr.waitedMs() / 1000.0));
        }
        return out;
    }

    /**
     * 锁内完成「读盘 → 匹配 → 写回」，整段原子，别的会话/批次看不到中间态。
     *
     * <p>CAS 语义相对原实现做了关键改动：陈旧不再一律拒写，而是<b>先在最新内容上重试匹配</b>——
     * old_text 仍唯一命中就说明外部改动没碰到目标区间，直接落上（乐观重放），一次额外轮次都不产生。
     * 只有目标区间真被改掉/变得不唯一时才报 ERR_EDIT_STALE，且把最新片段一并带回，
     * 让模型免掉一次 read_file 全量重读就能重编。[OC core/tool/edit.ts:191][详细设计 §374]
     */
    private ToolOutput applyEdit(Path resolved, String sid, String oldText, String newText, boolean all)
            throws IOException {
        String content = Files.readString(resolved, StandardCharsets.UTF_8);
        boolean stale = FileStates.wasRead(sid, resolved) && !FileStates.unchangedSinceRead(sid, resolved, content);

        MatchResult mr = ladder(content, oldText);
        if (mr.count == 0) {
            // 陈旧 + 找不到 → 是并发改动吃掉了目标区间，报 STALE（比 NOT_FOUND 更准，救援方向也不同）
            return stale
                    ? ToolOutput.error(staleText(resolved, content, oldText))
                    : ToolOutput.error(ToolPrompts.EDIT_NOT_FOUND);
        }
        if (mr.count > 1 && !all) {
            // 歧义是"不知道改哪一处"，与陈旧是两回事；这里报 STALE 会把救援方向带偏。
            // 但陈旧时不附带区间窗口：多处命中让"附近内容"失去定位意义，白占 token。
            return ToolOutput.error(String.format(ToolPrompts.EDIT_MULTI_MATCH, mr.count));
        }
        // 阶梯可能归一化了行尾/空白：命中来自哪档就在哪个基准串上替换。
        String base = mr.normalizedContent != null ? mr.normalizedContent : content;
        String needle = mr.normalizedOld;
        String result;
        if (all && needle != null && mr.count > 1) {
            result = base.replace(needle, newText);
        } else if (all && needle == null) {
            result = content.replace(oldText, newText);
        } else {
            result = base.substring(0, mr.first) + newText + base.substring(mr.first + mr.matchLen);
        }
        FileStates.writeAtomicUtf8(resolved, result);
        FileStates.markChanged(sid, resolved, result);
        String note = stale ? ToolPrompts.EDIT_REPLAYED_NOTE : "";
        return ToolOutput.ok(String.format(ToolPrompts.EDIT_OK_TMPL, mr.level) + note);
    }

    /**
     * 陈旧且目标区间已被改动：给出「谁改了 + 现在长什么样」的可直接重编证据。
     *
     * <p>刻意不把整个文件贴回来（一次 read_file 全量重读要 8~15K token），只用 old_text
     * 的首个非空锚点行定位，命中就带 ±{@value #STALE_CONTEXT_PAD} 行窗口。
     */
    private static String staleText(Path resolved, String content, String oldText) {
        long ageSec = Math.max(0, (System.currentTimeMillis() - FileStates.mtimeMs(resolved)) / 1000);
        List<String> cons = FileStates.linesOf(content);
        StringBuilder sb = new StringBuilder(String.format(ToolPrompts.EDIT_STALE, ageSec, cons.size()));
        int at = anchorLine(content, oldText, cons);
        if (at < 0) {
            sb.append(ToolPrompts.EDIT_STALE_NO_ANCHOR);
        } else {
            sb.append(ToolPrompts.EDIT_STALE_NEAR_HEAD).append(window(cons, at, STALE_CONTEXT_PAD))
                    .append(ToolPrompts.EDIT_STALE_NEAR_TAIL);
        }
        return sb.toString();
    }

    /**
     * 找 old_text 在最新内容里的锚点行下标（0-based）。
     *
     * <p>取「最长的非空行」而不是首行——首行常是纯符号或空行，满文件都是命中，反而误导。
     * 行口径用 {@link FileStates#linesOf}，与 read_file 显示的行号严格一致，
     * 否则模型按提示里的行号写 old_text 会持续 EDIT_NOT_FOUND。
     */
    private static int anchorLine(String content, String oldText, List<String> cons) {
        String best = "";
        for (String o : FileStates.linesOf(oldText)) {
            String t = o.strip();
            // 至少 6 个非空白字符才具备定位价值
            if (t.replaceAll("\\s", "").length() >= 6 && t.length() > best.length()) best = t;
        }
        if (best.isEmpty()) return -1;
        int exact = -1, fuzzy = -1;
        for (int i = 0; i < cons.size(); i++) {
            String c = cons.get(i);
            if (c.equals(best)) {
                exact = i;
                break;
            }
            if (fuzzy < 0 && c.strip().equals(best)) fuzzy = i;
        }
        return exact >= 0 ? exact : fuzzy;
    }

    /** 以 at 为中心取 ±pad 行，带行号前缀（与 read_file 同格式，模型不用换读法）。 */
    private static String window(List<String> cons, int at, int pad) {
        int from = Math.max(0, at - pad);
        int to = Math.min(cons.size() - 1, at + pad);
        StringBuilder sb = new StringBuilder();
        for (int i = from; i <= to; i++) {
            String ln = cons.get(i);
            if (ln.length() > dev.harnessj.common.ToolDefaults.DEF_READ_MAX_LINE_LENGTH) {
                // 与 read_file 同口径：按 code point 裁，别把代理对劈成游离高位（会污染返回给模型的 JSON）。
                ln = FileStates.clipAtCp(ln, dev.harnessj.common.ToolDefaults.DEF_READ_MAX_LINE_LENGTH) + "...";
            }
            sb.append(sb.length() > 0 ? "\n" : "").append(i + 1).append(": ").append(ln);
        }
        return sb.toString();
    }

    /** 陈旧窗口半径：够看清被改动的那段，又不至于变成一次迷你 read_file。 */
    private static final int STALE_CONTEXT_PAD = 4;

    private record MatchResult(int count, int first, int matchLen, String level, String normalizedContent,
                               String normalizedOld) {
    }
}
