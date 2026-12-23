package dev.harnessj.engine;

import dev.harnessj.common.EngineDefaults;
import dev.harnessj.schema.Part;
import dev.harnessj.store.Task;

import java.util.List;

/**
 * 引擎的<b>无状态纯函数</b>集合（2026-12-22 拆分第二步，从 {@code AgentEngine} 搬出）。
 *
 * <p>准入判据（对应拆分评估 §D3 的统一收口规矩）：只允许"输入不可变值 → 输出值"的函数，
 * <b>不得持有任何字段、不得读 store / gauge / registry / config</b>。一旦某函数需要取数，
 * 它就属于别的簇（HistoryView / WindowGauge / TurnDecider / CompactionCoordinator），
 * 别塞进这里 —— 静态类持有状态是这次拆分明确要防的回退。
 *
 * <p>可见性说明：这些方法在 {@code AgentEngine} 内原为 {@code private static}，跨文件后
 * 放宽为 package-private；{@link #derivedTitle} 原本就是 package-private，保持不变。
 * 放宽只为编译，不代表可被 engine 包外使用（本类不导出）。
 */
final class EngineSupport {

    private EngineSupport() {
    }

    /** 事件/日志用的短预览，超长截到 {@code DEF_PREVIEW_CHARS} 并加省略号。 */
    static String preview(String s) {
        if (s == null) return "";
        int max = EngineDefaults.DEF_PREVIEW_CHARS;
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    /** 观测用极简 JSON 对象（字符串值自动加引号并转义，数字/布尔原样）。 */
    static String obj(Object... kv) {
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i + 1 < kv.length; i += 2) {
            if (i > 0) sb.append(',');
            sb.append('"').append(kv[i]).append("\":");
            Object v = kv[i + 1];
            if (v instanceof String str) {
                sb.append('"').append(str.replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
            } else {
                sb.append(v);
            }
        }
        return sb.append('}').toString();
    }

    /**
     * 第一句会话建立后用首条用户消息命名（仅当仍是默认名，用户改名后不再覆盖 —— 那条判断
     * 在调用方 {@code AgentEngine}，本函数只做纯文本裁剪）。
     */
    static String derivedTitle(String text) {
        if (text == null) return "";
        String oneLine = text.strip().replaceAll("\\s+", " ");
        if (oneLine.length() > 40) oneLine = oneLine.substring(0, 40).stripTrailing() + "…";
        return oneLine;
    }

    /**
     * 推理/文本 parts 的插入位点：跳过开头的连续 {@link Part.Reasoning}，把正文插在工具 parts 之前
     * （落库顺序契约：推理 → 文本 → 工具 → StepFinish）。
     */
    static int countToolPrefix(List<Part> ps) {
        int i = 0;
        for (Part p : ps) {
            if (p instanceof Part.Reasoning) i++;
            else break;
        }
        return i;
    }

    /** 从 bash 工具的 args JSON 里取 {@code command}；解析失败回落原文（交给权限层按整串判）。 */
    static String extractCommand(String argsJson) {
        try {
            var node = dev.harnessj.tool.ToolRegistry.mapper()
                    .readTree(argsJson == null || argsJson.isBlank() ? "{}" : argsJson);
            return node.path("command").asText(argsJson == null ? "" : argsJson);
        } catch (Exception e) {
            return argsJson == null ? "" : argsJson;
        }
    }

    /** 任务队列条目的 id（sealed 接口两支同名字段，这里只是取值分派）。 */
    static String taskIdOf(Task t) {
        return t instanceof Task.Compaction c ? c.taskId() : ((Task.Subtask) t).taskId();
    }

    // 注：按 id 字典序取"最新一条"的两个函数（last / lastNonObservation）以及 usageAnchor
    // 刻意<b>不在本类</b> —— 它们带"哪条算 last visible / 哪个锚点算可信基线"的业务规则，
    // 按拆分评估 §D2 的归属表归 HistoryView（同包的兄弟类，下一步落地）。
    // 这里留个指路注释而非空函数，是为了防止后来者"顺手补一个 last 在这边"造成同名双份残留。
}
