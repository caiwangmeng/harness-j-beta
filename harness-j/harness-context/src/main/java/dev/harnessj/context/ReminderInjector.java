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
    private static final java.util.regex.Pattern CMD_FIELD = java.util.regex.Pattern.compile(
            "\"command\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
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
        java.util.regex.Matcher cm = CMD_FIELD.matcher(raw);
        String cmd = cm.find() ? cm.group(1) : raw;
        java.util.regex.Matcher v = VERB.matcher(cmd);
        String verb = v.find() ? v.group(1) : cmd.split("\\s")[0];
        java.util.regex.Matcher h = HOST.matcher(cmd);
        return verb + (h.find() ? "@" + h.group(1) : "");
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
