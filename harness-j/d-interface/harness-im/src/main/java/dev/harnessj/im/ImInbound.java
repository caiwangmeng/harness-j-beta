package dev.harnessj.im;

/**
 * 归一化入站消息（通道实现负责从各家 SDK 的事件体里抠出这几个字段）。
 *
 * <p>刻意不带 SDK 类型：装配层（harness-cli）拿到它就能路由指令，换通道零改动。
 *
 * @param chatId      会话/群 id，映射到 harness session 的键
 * @param chatType    {@code p2p} 单聊 / {@code group} 群聊（各家命名由实现层归一到这里）
 * @param messageId   平台消息 id（回消息时 reply 引用它）
 * @param senderId    发送者开放平台 id（用于 dm_allowlist 校验）
 * @param senderName    发送者显示名（仅用于卡片署名与日志，可能为空）
 * @param text        纯文本内容（已去掉 @机器人 的占位）
 * @param mentionedBot 是否 @ 了机器人
 * @param mentionAll  是否 @ 了所有人
 */
public record ImInbound(String chatId, String chatType, String messageId, String senderId,
                        String senderName, String text, boolean mentionedBot, boolean mentionAll) {

    public static final String DM = "p2p";
    public static final String GROUP = "group";

    public boolean isGroup() {
        return GROUP.equalsIgnoreCase(chatType);
    }

    public boolean isCommand() {
        return text != null && text.trim().startsWith("/");
    }

    /** 去掉 @ 段与首尾空白后的有效载荷；空文本返回空串（语音/图片场景由实现层填占位符）。 */
    public String payload() {
        return text == null ? "" : text.trim();
    }

    /** 用于日志：绝不包含原文全文（可能含密钥），只给长度与前缀。 */
    public String brief() {
        String t = payload();
        return "chat=" + shortId(chatId) + " type=" + chatType + " len=" + t.length()
                + (t.isEmpty() ? "" : " head=" + t.substring(0, Math.min(40, t.length())).replace('\n', ' '));
    }

    static String shortId(String s) {
        if (s == null || s.isEmpty()) return "-";
        return s.length() <= 10 ? s : s.substring(0, 6) + "…" + s.substring(s.length() - 4);
    }

    /** mentions 列表当前只用来判断是否 @ 了机器人，保留扩展位。 */
    public static ImInbound of(String chatId, String chatType, String messageId, String senderId,
                               String text, boolean mentionedBot) {
        return new ImInbound(chatId, chatType, messageId, senderId, "", text, mentionedBot, false);
    }

    /** 便于实现层从资源消息（语音/图片）构造占位入站。 */
    public ImInbound withText(String newText) {
        return new ImInbound(chatId, chatType, messageId, senderId, senderName, newText, mentionedBot, mentionAll);
    }
}
