package dev.harnessj.tool.builtin;

import dev.harnessj.schema.ToolDefinition;
import dev.harnessj.tool.BaseTool;
import dev.harnessj.tool.ToolOutput;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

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
        return "edit_file";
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
                  "old_text":{"type":"string","description":"要被替换的原文，需足够上下文以保证在文件中唯一"},
                  "new_text":{"type":"string","description":"替换后的新内容"},
                  "replace_all":{"type":"boolean","description":"true 则替换所有匹配"}},
                 "required":["path","old_text","new_text"]}""";
        return new ToolDefinition("edit_file",
                "精准字符串替换编辑。old_text 必须在文件中唯一（除非 replace_all）；失败请先 read_file 确认内容与缩进。", schema);
    }

    @Override
    public ToolOutput execute(Context ctx) throws Exception {
        Path resolved = Paths.resolveIn(ctx.workDir(), ctx.str("path", null));
        if (resolved == null) return ToolOutput.error("缺少 path 参数");
        String oldText = ctx.str("old_text", null);
        String newText = ctx.str("new_text", "");
        boolean all = ctx.bool("replace_all", false);
        if (oldText == null) return ToolOutput.error("缺少 old_text 参数");
        if (!Files.exists(resolved))
            return ToolOutput.error("文件不存在: " + resolved + "，请先确认路径或改用 write_file");

        String content = Files.readString(resolved, StandardCharsets.UTF_8);

        // CAS：read 后文件被外部改动 → 拒绝盲写。[OC core/tool/edit.ts:191]
        if (FileStates.wasRead(resolved) && !FileStates.unchangedSinceRead(resolved, content)) {
            return ToolOutput.error("文件在批准后已被外部修改 (ERR_STALE_CONTENT)。请重新 read_file 后再编辑。");
        }

        MatchResult mr = ladder(content, oldText);
        if (mr.count == 0) {
            return ToolOutput.error("未找到 old_text (ERR_EDIT_NOT_FOUND)。请先用 read_file 重读最新内容与缩进后再编辑。");
        }
        if (mr.count > 1 && !all) {
            return ToolOutput.error("模糊匹配到 " + mr.count + " 处 (ERR_EDIT_MULTI_MATCH)。请在 old_text 增加上下相邻行以保证唯一，或用 replace_all。");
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
        Files.writeString(resolved, result, StandardCharsets.UTF_8);
        FileStates.markChanged(resolved, result);
        return ToolOutput.ok("编辑成功 (" + mr.level + ")");
    }

    private record MatchResult(int count, int first, int matchLen, String level, String normalizedContent,
                               String normalizedOld) {
    }
}
