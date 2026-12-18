package dev.harnessj.context;

import dev.harnessj.common.ContextDefaults;
import dev.harnessj.common.prompts.ReminderPrompts;
import dev.harnessj.common.ToolNames;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * System Reminders 防死循环：滑动窗口统计相同指纹连续失败，≥阈值时在下一轮推理前
 * 伪装最新 User 消息注入严厉警告（利用近因效应）。成功即复位。[JC F-15][详细设计 §4.5]
 *
 * <p>与 Recovery 正交：Recovery 改内容(单点定向)，Reminders 加消息(跨 Turn 强打断)。
 * 阈值 3 与 opencode DOOM_LOOP_THRESHOLD=3 交叉验证。[OC processor.ts:29]
 */
public final class ReminderInjector {

    public static final int THRESHOLD = ContextDefaults.DEF_DOOM_LOOP_THRESHOLD;
    /**
     * 命令动词：bash 里最该被识别的几类（网络/构建/解释器）。
     */
    private static final java.util.regex.Pattern VERB = java.util.regex.Pattern.compile(
            "\\b(curl|wget|git|mvn|gradle|npm|pnpm|yarn|pip3?|python3?|node|java|docker|ssh|nc|make|ls|find|grep|sed|awk|brew)\\b");
    private static final java.util.regex.Pattern HOST = java.util.regex.Pattern.compile(
            "https?://([A-Za-z0-9.\\-]+)");
    /**
     * 参与「动词+host」归一的命令体上限。VERB/HOST 两个模式实测到 200 万字符都不炸
     * （循环体内是单一字符类，无分支可回溯），这道闸是防御性的：真实 heredoc 动辄几十 KB，
     * 而归一只需要命令开头那几个 token。
     */
    static final int NORMALIZE_CAP = 4096;
    private final Map<String, Integer> consecutiveFailures = new ConcurrentHashMap<>();

    /**
     * 指纹 = toolName + 归一化参数。
     *
     * <p>bash 特例：按「动词 + host」归一。真实会话里模型连换 4 个 URL 探同一个站点，
     * 参数每次都不同 → 老指纹永远计不到阈值；归一后同域名的重复失败会正常触发提醒。
     */
    public static String fingerprint(String toolName, String args) {
        return toolName + ":" + Integer.toHexString(normalize(toolName, args).hashCode());
    }

    /**
     * 严格指纹：工具名 + 空白归一后的<b>完整参数</b>，不做「动词+host」归一。
     *
     * <p>{@link #fingerprint} 的粗归一是为「注入警告」设计的——误伤只是多一句提醒，代价低。
     * 但 doom 拦停会真的拒绝对模型的一次调用，必须零误伤：实测粗归一会让
     * {@code grep X a.java} 与 {@code grep Y b.java} 同指纹，连续几次"无匹配"就把后续
     * 正常探索一并拒掉。拦停判据因此只看「同参数 + 同输出」这种可证伪的空转。
     */
    public static String strictFingerprint(String toolName, String args) {
        return toolName + ":" + Integer.toHexString(normalizeArgs(args).hashCode());
    }

    static String normalizeArgs(String args) {
        return args == null ? "" : args.replaceAll("\\s+", " ").trim();
    }

    static String normalize(String toolName, String args) {
        String raw = normalizeArgs(args);
        if (!ToolNames.BASH.equals(toolName)) return raw;
        // 边扫边停在 NORMALIZE_CAP：几十 KB 的 heredoc 不再整段拼成新串
        String cmd = scanCommandField(raw, NORMALIZE_CAP);
        if (cmd == null) cmd = raw.length() > NORMALIZE_CAP ? raw.substring(0, NORMALIZE_CAP) : raw;
        java.util.regex.Matcher v = VERB.matcher(cmd);
        String verb = v.find() ? v.group(1) : firstToken(cmd);
        java.util.regex.Matcher h = HOST.matcher(cmd);
        return verb + (h.find() ? "@" + h.group(1) : "");
    }

    /** 测试/对照用：不设上限地取完整 command 值（调用方需自行保证输入不超栈安全线）。 */
    static String scanCommandField(String json) {
        return scanCommandField(json, Integer.MAX_VALUE - 1);
    }

    /** 命令首个 token（动词表未命中时的兜底）。避免 split 在大输入上再分配整串数组。 */
    private static String firstToken(String cmd) {
        int i = 0;
        while (i < cmd.length() && cmd.charAt(i) == ' ') i++;
        int j = i;
        while (j < cmd.length() && cmd.charAt(j) != ' ') j++;
        return cmd.substring(i, j);
    }

    /**
     * 从 bash 的 args JSON 里取 {@code "command"} 字段值（未命中返回 null）。
     *
     * <p><b>刻意不用正则</b>。原实现是
     * {@code "command"\s*:\s*"((?:[^"\\]|\\.)*)"}，这类「量词内含分支」的写法在 JDK 的
     * 回溯式匹配器里每消费 1 个字符要压约 6 层活的 Java 栈帧（{@code Pattern$Loop →
     * GroupTail → BranchConn → CharProperty → Branch} 循环），栈深随输入线性增长：
     * 实测 args 长度 ≥1650 即抛 {@link StackOverflowError}（5000/20 万/200 万字符一律炸，
     * 平台线程与虚拟线程无差别）。而 {@code Error} 抛在 {@code executeToolCalls} 的
     * observation 回填循环里，会把整轮 run 打成 {@code 原因=error:java.lang.StackOverflowError}
     * ——实测占最近 19 次 run 中的 10 次。
     *
     * <p>改成正则等价的手写单遍扫描（同输入实测 30 万字符 OK）：状态机无递归，栈深恒定。
     * 不引 Jackson 是为了不给 harness-context 加 JSON 依赖（该能力在 harness-llm 侧）。
     *
     * <p>扫到 {@code stopAfter} 个字符即返回前缀，不再往 StringBuilder 里堆整段 heredoc
     * （200 万字符的 args 白拼一次大字符串）。短输入不受影响，与老正则逐字节等价。
     */
    static String scanCommandField(String json, int stopAfter) {
        int i = indexOfCommandKey(json);
        if (i < 0) return null;
        while (i < json.length() && (json.charAt(i) == ' ' || json.charAt(i) == '\t'
                || json.charAt(i) == '\n' || json.charAt(i) == '\r')) i++; // 键后空白
        if (i >= json.length() || json.charAt(i) != ':') return null;
        i++;
        while (i < json.length() && (json.charAt(i) == ' ' || json.charAt(i) == '\t'
                || json.charAt(i) == '\n' || json.charAt(i) == '\r')) i++;
        if (i >= json.length() || json.charAt(i) != '"') return null;
        // 注意别写成 stopAfter + 16：不设上限时 stopAfter≈MAX_VALUE，加法会溢出成负数
        StringBuilder sb = new StringBuilder(Math.min(Math.min(stopAfter, json.length() - i) + 16, 1 << 16));
        for (i++; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '\\') {
                // 与原正则同语义：\\. 原样吃掉两个字符（<b>不</b>解码转义）。
                // 归一只看动词与 host，解码与否不影响判据；保持逐字节等价才能让
                // 这次改动除「截断上限」外零行为漂移（见 ReminderInjectorFingerprintTest 等价断言）。
                sb.append(c);
                if (i + 1 < json.length()) sb.append(json.charAt(++i));
                if (sb.length() > stopAfter) return sb.substring(0, stopAfter); // 超长前缀即够归一
                continue;
            }
            if (c == '"') return sb.toString();      // 闭合引号（空串也算命中，与原正则一致）
            sb.append(c);
            if (sb.length() > stopAfter) return sb.substring(0, stopAfter);
        }
        return null;   // 无闭合引号（args 被上游截断）→ 按「抓不到」处理，交回调用方兜底
    }

    /** 定位 {@code "command"} 键之后第一个字符的位置（跳过键本身与紧随的引号）。 */
    private static int indexOfCommandKey(String json) {
        int from = 0;
        while (true) {
            int k = json.indexOf("\"command\"", from);
            if (k < 0) return -1;
            int p = k + "\"command\"".length();
            while (p < json.length() && (json.charAt(p) == ' ' || json.charAt(p) == '\t'
                    || json.charAt(p) == '\n' || json.charAt(p) == '\r')) p++;
            if (p < json.length() && json.charAt(p) == ':') return p;
            from = k + 1;   // 是某个值里的同名串，继续找
        }
    }

    /**
     * 记录一次结果；返回应注入的警告文本（null=无需）。成功后复位全表。
     */
    public String record(String fp, boolean isError) {
        if (!isError) {
            consecutiveFailures.clear();
            return null;
        }
        int c = consecutiveFailures.merge(fp, 1, Integer::sum);
        if (c >= THRESHOLD) {
            return String.format(ReminderPrompts.DOOM_LOOP_REMINDER, c);
        }
        return null;
    }

    public void reset() {
        consecutiveFailures.clear();
    }
}
