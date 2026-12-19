package dev.harnessj.common;

/**
 * 引擎注入记账事件的 payload 构造器（{@code event.type = "injection"}）。
 *
 * <p>写入点分散在两处模块（harness-engine 的 recovery/reminder 侧、harness-context 的压缩续跑侧），
 * 但<b>字段格式必须一字不差</b>——事后对账靠 {@code recentEventPayloads(sid,"injection",N)} 解析，
 * 格式漂移会让对账静默漏行。所以集中在这里，而不是各自拼字符串。
 *
 * <p>字段：
 * <ul>
 *   <li>{@code kind}：注入种类。取值 {@code recovery:<ERR码>} / {@code reminder:doom_loop} /
 *       {@code compaction:continue}；稳定枚举是将来做证伪回路（ProvenanceChecker）的前提。</li>
 *   <li>{@code turn}：所在模型轮次；{@code -1} = 不在 run 上下文（如手动压缩），<b>刻意不伪造成 0</b>。</li>
 *   <li>{@code tool}：相关工具名，可为空串。</li>
 *   <li>{@code targetMessageId}：注入落到哪条消息，用于与 message 表双向对账。</li>
 *   <li>{@code len}：文案长度。<b>不存全文</b>——全文已在 message 表，事件表只需可对账与计数。</li>
 * </ul>
 */
public final class InjectionEvent {

    /** 事件类型名（写 event 表的 type 列，也是读取侧的过滤键）。 */
    public static final String TYPE = "injection";

    /** turn 缺省值：调用方没有 run 上下文时用它，表示"未知"而非"第 0 轮"。 */
    public static final int TURN_UNKNOWN = -1;

    private InjectionEvent() {
    }

    public static String payload(String kind, int turn, String tool, String targetMessageId, String text) {
        return "{\"kind\":\"" + esc(kind) + '"'
                + ",\"turn\":" + turn
                + ",\"tool\":\"" + esc(tool) + '"'
                + ",\"targetMessageId\":\"" + esc(targetMessageId) + '"'
                + ",\"len\":" + (text == null ? 0 : text.length()) + "}";
    }

    /**
     * 字段值转义。写入的都是引擎自己生成的短串（错误码/工具名/消息 id），
     * 但工具名与 kind 可能来自模型入参，故仍做完整转义，保证不破坏 JSON 结构。
     */
    private static String esc(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.toString();
    }
}
