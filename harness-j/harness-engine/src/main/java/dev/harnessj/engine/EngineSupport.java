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

    /**
     * 取<b>尾部</b>至多 64 个字符（{@link #preview} 取头部，两者用途相反故不合并）。
     *
     * <p>为「提前交卷」判据留的：征询句的特征在句尾（「…要我提交吗？」「…还是先进 P1？」），
     * 截头部只会看到主语，判不出这是问还是陈述。
     *
     * <p>只留 64 字符而非常驻整段正文：本值写在 per-run 的 {@link RunState} 上，而 serve
     * 是同 JVM 多会话并发，长 run 里每步都攥着整段文本会把堆往
     * {@code -XX:SoftMaxHeapSize=384m} 以上顶，触发的是代价最高的那种回收。
     */
    static String tail64(CharSequence s) {
        if (s == null || s.length() == 0) return "";
        int max = 64;
        return s.length() <= max ? s.toString() : "…" + s.toString().substring(s.length() - max);
    }

    /**
     * 这段文本是否<b>像在征求授权</b>（「要我提交，还是你先看一遍？」／「需要我再重启吗？」）。
     *
     * <p>用途仅限给「提前交卷」观测事件打 {@code asking} 标注，<b>不参与任何判定</b>：
     * 真启用补发时它是豁免条件 —— 对一句「要我 commit 吗？」发「现在就用工具执行它」，
     * 等于引擎亲手把询问变成越权写操作。
     *
     * <p>判据只看<b>尾部</b>（所以调用方传 {@link #tail64} 的结果）：征询一律是句子的最后
     * 一个动作，句中出现的「是否」多是在陈述内容而非提问。
     *
     * <p>刻意保守 —— <b>只放宽不误伤</b>的方向：漏判只是让第 2 步少一条豁免数据，
     * 误判成征询才会漏掉真正该救的交卷。故用封闭的疑问标记（句末 ?／？、或句末带「吗／呢」），
     * 不去猜「还是」「要不要」这类也能出现在陈述句里的词。
     */
    static boolean isAsking(String tail) {
        if (tail == null || tail.isEmpty()) return false;
        String t = tail.trim();
        if (t.isEmpty()) return false;
        char last = t.charAt(t.length() - 1);
        if (last == '?' || last == '？') return true;
        // 「……行吗」「……对吧」「……是不是」—— 问词在末尾两三个字内才算提问
        int n = t.length();
        if (n >= 2) {
            String end = t.substring(Math.max(0, n - 3));
            return end.contains("吗") || end.contains("呢") || end.contains("吧");
        }
        return false;
    }

    /**
     * 尾部是否像在<b>声明还有动作没做</b>（「让我看一下 X」「接下来验证 Y」）。
     * 给观测事件打 {@code plan} 标注用，<b>不参与判定</b>。
     *
     * <p>词表刻意保守，只收<b>第一人称 + 未来动作</b>这一类强指向的：「现在」「回到」
     * 单独出现也可能是陈述（「现在只剩 .gitignore 了」），故一律要求带看/查/验证/改这类动词，
     * 否则会把上一轮那条 130 字符正样本（「装配层的压缩模型<b>也要看一眼</b>」）漏掉。
     *
     * <p>词表放在方法内而非类字段：{@code EngineSupport} 的准入判据是"无状态纯函数"
     * （见类注释），静态数组字段正是这次拆分明确要防的回退。
     */
    static boolean isPlanTail(String tail) {
        if (tail == null || tail.isEmpty()) return false;
        if (firstMark(tail,
                "让我", "我先", "我来", "我去", "我再", "接下来", "下一步", "下面我",
                "还要", "待会", "先看", "先查", "再看", "再查", "也要看", "接着做") != null) {
            return true;
        }
        // 「现在」单独出现太可能是陈述（「现在只剩 .gitignore 了」），必须配动词才算计划
        return tail.contains("现在") && hasVerb(tail);
    }

    /** 尾部是否像在<b>宣布这一步已做完</b>（「已确认」「全部完成」）—— 合法短收尾，第 2 步该豁免。 */
    static boolean isConclusionTail(String tail) {
        if (tail == null || tail.isEmpty()) return false;
        return firstMark(tail,
                "完成", "已收到", "都跑完", "已确认", "已核实", "没问题", "已通过", "校验通过",
                "全部", "收尾", "以上", "结论", "无需", "不必", "不用", "已清理") != null;
    }

    private static String firstMark(String s, String... marks) {
        for (String m : marks) if (s.contains(m)) return m;
        return null;
    }

    private static boolean hasVerb(String s) {
        return firstMark(s, "看", "查", "验证", "确认", "核实", "改", "读", "跑", "试") != null;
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
