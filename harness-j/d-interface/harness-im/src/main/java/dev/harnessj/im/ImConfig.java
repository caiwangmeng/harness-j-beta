package dev.harnessj.im;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * IM 通道配置（不可变值对象）。
 *
 * <p><b>为什么是扁平 Map 而不是直接吃 JSON</b>：本模块属 {@code d-interface} 契约层，受
 * DependencyGateTest「契约层必须纯 JDK」约束，不能引 jackson。JSON/env 的解析由装配层
 * （harness-cli 的 {@code ImBridge}）完成后交进来，实现层只见这个值对象——换通道、换配置
 * 格式都不动实现层。
 *
 * <p>缺省即安全：{@link #fromMap} 对任何缺失/畸形字段都退回 {@code ImDefaults} 的默认值，
 * 绝不抛异常。配置解析失败导致 serve 起不来，是比飞书连不上严重得多的故障。
 */
public final class ImConfig {

    private final boolean enabled;
    private final String channel;
    private final String appId;
    private final String appSecret;
    private final String transport;
    private final String domain;
    private final String verificationToken;
    private final String encryptKey;
    private final String dmMode;
    private final List<String> dmAllowlist;
    private final List<String> groupAllowlist;
    private final boolean requireMention;
    private final boolean respondToMentionAll;
    private final boolean serializeChat;
    private final int historyTurns;
    private final int sessionListLimit;
    private final int pendingPollSeconds;
    /** 看门狗告警阈值（秒）；0=关闭。口径见 {@link ImDefaults#DEF_WATCHDOG_STALE_SECONDS}。 */
    private final int watchdogStaleSeconds;
    private final int textChunkChars;
    private final int streamThrottleMs;
    private final int streamThrottleChars;
    private final String streamInitialText;
    private final boolean shareWebSessions;
    /** 工具单次失败是否单独推卡片；默认 false（口径见 {@link ImDefaults#KEY_PUSH_TOOL_ERROR}）。 */
    private final boolean pushToolError;
    /** 生成过程是否流式 patch；默认 false（口径见 {@link ImDefaults#KEY_PUSH_STREAM}）。 */
    private final boolean pushStream;
    private final boolean menuEnabled;
    private final List<String> menuNewSessionKeys;
    private final List<String> menuListSessionKeys;
    private final List<String> menuHelpKeys;
    private final List<String> menuConsoleKeys;
    private final String webBaseUrl;
    /** AppLink 打开模式（{@code ImDefaults.APP_MODE_*}）；空串=不套 AppLink，发裸链接。 */
    private final String webAppMode;

    private ImConfig(Map<String, Object> m) {
        this.enabled = bool(m, ImDefaults.KEY_ENABLED, false);
        this.channel = str(m, ImDefaults.KEY_CHANNEL, ImDefaults.DEF_CHANNEL);   // 默认关：不启用不影响其他所有功能
        this.appId = str(m, ImDefaults.KEY_APP_ID, "");
        this.appSecret = str(m, ImDefaults.KEY_APP_SECRET, "");
        this.transport = str(m, ImDefaults.KEY_TRANSPORT, ImDefaults.DEF_TRANSPORT);
        this.domain = str(m, ImDefaults.KEY_DOMAIN, ImDefaults.DEF_DOMAIN);
        this.verificationToken = str(m, ImDefaults.KEY_VERIFICATION_TOKEN, "");
        this.encryptKey = str(m, ImDefaults.KEY_ENCRYPT_KEY, "");
        this.dmMode = str(m, ImDefaults.KEY_DM_MODE, ImDefaults.DEF_DM_MODE);
        this.dmAllowlist = list(m, ImDefaults.KEY_DM_ALLOWLIST);
        this.groupAllowlist = list(m, ImDefaults.KEY_GROUP_ALLOWLIST);
        this.requireMention = bool(m, ImDefaults.KEY_REQUIRE_MENTION, true);
        this.respondToMentionAll = bool(m, ImDefaults.KEY_RESPOND_TO_MENTION_ALL, false);
        // 串行默认关：同会话单 run 已由 harness-cli 侧的 busy 表保证，两层都开只会叠加延迟。
        this.serializeChat = bool(m, ImDefaults.KEY_SERIALIZE_CHAT, false);
        this.historyTurns = Math.max(1, integer(m, ImDefaults.KEY_HISTORY_TURNS, ImDefaults.DEF_HISTORY_TURNS));
        this.sessionListLimit = Math.max(1, integer(m, ImDefaults.KEY_SESSION_LIST_LIMIT, ImDefaults.DEF_SESSION_LIST_LIMIT));
        this.pendingPollSeconds = Math.max(0, integer(m, ImDefaults.KEY_PENDING_POLL_SECONDS, ImDefaults.DEF_PENDING_POLL_SECONDS));
        this.watchdogStaleSeconds = Math.max(0, integer(m, ImDefaults.KEY_WATCHDOG_STALE_SECONDS, ImDefaults.DEF_WATCHDOG_STALE_SECONDS));
        this.textChunkChars = Math.max(200, integer(m, ImDefaults.KEY_TEXT_CHUNK_CHARS, ImDefaults.DEF_TEXT_CHUNK_CHARS));
        this.streamThrottleMs = Math.max(100, integer(m, ImDefaults.KEY_STREAM_THROTTLE_MS, ImDefaults.DEF_STREAM_THROTTLE_MS));
        this.streamThrottleChars = Math.max(10, integer(m, ImDefaults.KEY_STREAM_THROTTLE_CHARS, ImDefaults.DEF_STREAM_THROTTLE_CHARS));
        this.streamInitialText = str(m, ImDefaults.KEY_STREAM_INITIAL_TEXT, ImDefaults.DEF_STREAM_INITIAL_TEXT);
        this.shareWebSessions = bool(m, ImDefaults.KEY_SHARE_WEB_SESSIONS, true);
        // 默认不推工具失败：IM 是"人看"的通道，逐条报错会把审批挤下去；
        // 想回到旧行为（每次失败都插一条 danger 卡片）在配置里写 push_tool_error: true。
        this.pushToolError = bool(m, ImDefaults.KEY_PUSH_TOOL_ERROR, false);
        // 默认不流式：飞书侧边栏里一条被反复改写几十次的消息没有可读性，还持续吃 patch 限流；
        // 增量文本仍会在收尾时作为一条完整结论推出，内容不丢。
        this.pushStream = bool(m, ImDefaults.KEY_PUSH_STREAM, false);
        // 菜单默认开：菜单项在开发者后台配置，服务端不认 event_key 时也只是记一行 debug，
        // 关掉它反而会让"已配好菜单但服务端不响应"这种最难排的情况静默发生。
        this.menuEnabled = bool(m, ImDefaults.KEY_MENU_ENABLED, true);
        this.menuNewSessionKeys = keys(m, ImDefaults.KEY_MENU_NEW_SESSION_KEYS, ImDefaults.MENU_EVENT_NEW_SESSION);
        this.menuListSessionKeys = keys(m, ImDefaults.KEY_MENU_LIST_SESSION_KEYS, ImDefaults.MENU_EVENT_LIST_SESSIONS);
        this.menuHelpKeys = keys(m, ImDefaults.KEY_MENU_HELP_KEYS, ImDefaults.MENU_EVENT_HELP);
        this.menuConsoleKeys = keys(m, ImDefaults.KEY_MENU_CONSOLE_KEYS, ImDefaults.MENU_EVENT_CONSOLE);
        // 空串要归一成 ""：str() 缺省会退回 def，这里 def 传 "" 拿不到"未配置"与"配了空串"的区别，
        // 而 ImBridge 要靠空串决定自己拼本机地址，故直接取原始值。
        Object w = m.get(ImDefaults.KEY_WEB_BASE_URL);
        this.webBaseUrl = w == null ? "" : String.valueOf(w).trim();
        // 空=不套 AppLink（发裸链接）；显式写了值就必须是飞书认得的 mode，否则宁可退回默认值：
        // AppLink 的 mode 写错时飞书<b>不报错</b>，只是静默按普通窗口打开，
        // 表现是"侧边栏打不开"却查不到任何异常——归一在这里做掉比让实现层猜便宜。
        String mode = rawStr(m, ImDefaults.KEY_WEB_APP_MODE);
        this.webAppMode = mode.isEmpty() ? "" : normalizeAppMode(mode);
    }

    /** 原样取字符串（空串就是空串，不退回默认）：web_base_url / web_app_mode 都靠"空"表达"未配置"。 */
    private static String rawStr(Map<String, Object> m, String k) {
        Object v = m.get(k);
        return v == null ? "" : String.valueOf(v).trim();
    }

    /** AppLink mode 归一：大小写/中划线不敏感，未知值退回默认（sidebar-semi）而不是原样透传。 */
    private static String normalizeAppMode(String raw) {
        String k = raw.toLowerCase().replace('_', '-').strip();
        return switch (k) {
            case "sidebar", "side" -> ImDefaults.APP_MODE_SIDEBAR;
            case "sidebar-semi", "semi", "side-semi" -> ImDefaults.APP_MODE_SIDEBAR_SEMI;
            case "window", "win" -> ImDefaults.APP_MODE_WINDOW;
            case "appcenter", "app-center" -> ImDefaults.APP_MODE_APP_CENTER;
            default -> ImDefaults.DEF_WEB_APP_MODE;
        };
    }

    /** 事件标识别名列表：用户后台里可能填成 /new、new 之类，允许多别名，缺省用内置名。 */
    private static List<String> keys(Map<String, Object> m, String k, String def) {
        List<String> v = list(m, k);
        if (v.isEmpty()) return List.of(def);
        List<String> out = new ArrayList<>(v);
        if (!out.contains(def)) out.add(def);   // 内置名始终有效，别名只是加法不是替换
        return List.copyOf(out);
    }

    public static ImConfig fromMap(Map<String, Object> m) {
        return new ImConfig(m == null ? Collections.<String, Object>emptyMap() : m);
    }

    /** 全默认（enabled=false）：用于「没配飞书」时的空转装配。 */
    public static ImConfig disabled() {
        return new ImConfig(Collections.<String, Object>emptyMap());
    }

    /** 凭据齐不齐。装配层据此决定要不要真的起连接——缺凭据只降级，不打断 serve。 */
    public boolean ready() {
        return enabled && !appId.isBlank() && !appSecret.isBlank();
    }

    // ---------- 取值 ----------

    public boolean enabled() {
        return enabled;
    }

    /** 要启用哪个通道实现（对应 ImChannelProvider.name()）。 */
    public String channel() {
        return channel;
    }

    public String appId() {
        return appId;
    }

    public String appSecret() {
        return appSecret;
    }

    public String transport() {
        return transport;
    }

    public boolean websocket() {
        return !"webhook".equalsIgnoreCase(transport);
    }

    public String domain() {
        return domain;
    }

    public String verificationToken() {
        return verificationToken;
    }

    public String encryptKey() {
        return encryptKey;
    }

    public String dmMode() {
        return dmMode;
    }

    public List<String> dmAllowlist() {
        return dmAllowlist;
    }

    public List<String> groupAllowlist() {
        return groupAllowlist;
    }

    public boolean requireMention() {
        return requireMention;
    }

    public boolean respondToMentionAll() {
        return respondToMentionAll;
    }

    public boolean serializeChat() {
        return serializeChat;
    }

    public int historyTurns() {
        return historyTurns;
    }

    public int sessionListLimit() {
        return sessionListLimit;
    }

    public int pendingPollSeconds() {
        return pendingPollSeconds;
    }

    /** 看门狗告警阈值（秒）；0=关闭。 */
    public int watchdogStaleSeconds() {
        return watchdogStaleSeconds;
    }

    public int textChunkChars() {
        return textChunkChars;
    }

    public int streamThrottleMs() {
        return streamThrottleMs;
    }

    public int streamThrottleChars() {
        return streamThrottleChars;
    }

    public String streamInitialText() {
        return streamInitialText;
    }

    public boolean shareWebSessions() {
        return shareWebSessions;
    }

    /** 单次工具调用失败是否单独推一条卡片（默认 false；失败详情仍在 trace/Web 端与模型上下文里）。 */
    public boolean pushToolError() {
        return pushToolError;
    }

    /** 生成过程是否流式 patch 到聊天窗口（默认 false：只在收尾推一条结论，增量文本不丢）。 */
    public boolean pushStream() {
        return pushStream;
    }

    /** 是否响应机器人自定义菜单事件。 */
    public boolean menuEnabled() {
        return menuEnabled;
    }

    public List<String> menuNewSessionKeys() {
        return menuNewSessionKeys;
    }

    public List<String> menuListSessionKeys() {
        return menuListSessionKeys;
    }

    public List<String> menuHelpKeys() {
        return menuHelpKeys;
    }

    public List<String> menuConsoleKeys() {
        return menuConsoleKeys;
    }

    /** event_key 落在哪一组；都不属于返回 null。大小写与首尾空白不敏感。 */
    public String menuGroup(String eventKey) {
        String k = eventKey == null ? "" : eventKey.trim().toLowerCase();
        if (k.isEmpty()) return null;
        if (containsIgnoreCase(menuNewSessionKeys, k)) return GROUP_NEW;
        if (containsIgnoreCase(menuListSessionKeys, k)) return GROUP_LIST;
        if (containsIgnoreCase(menuConsoleKeys, k)) return GROUP_CONSOLE;
        if (containsIgnoreCase(menuHelpKeys, k)) return GROUP_HELP;
        return null;
    }

    public static final String GROUP_NEW = "new";
    public static final String GROUP_LIST = "list";
    public static final String GROUP_HELP = "help";
    /** 打开侧边栏网页应用（会话管理台）。 */
    public static final String GROUP_CONSOLE = "console";

    private static boolean containsIgnoreCase(List<String> l, String k) {
        for (String s : l) if (s != null && s.trim().equalsIgnoreCase(k)) return true;
        return false;
    }

    /**
     * 这个人（open_id）能不能在<b>私聊侧</b>驱动机器人。
     *
     * <p><b>为什么契约层要有这个方法</b>：SDK 的 {@code PolicyGate.evaluate} 只作用于
     * {@code NormalizedMessage}，也就是<b>只拦消息入站</b>。而菜单事件
     * （{@code application.bot.menu_v6}）是我们反射直插 dispatcher 拿到的，
     * <b>完全不过 PolicyGate</b> —— 于是 {@code dm_mode=allowlist} 时会出现"消息被拦、
     * 菜单却能驱动"的口径分裂：名单外的人点一下菜单，机器人照样主动私聊他一条回执。
     * 这比菜单不响应严重，所以判定口径必须由契约层统一给出，供宿主在菜单路径上自己执行。
     *
     * <p>取值语义与 SDK 对齐（{@code PolicyGate} 常量池实测只有 allowlist/disabled 两个分支，
     * 其余含 open/未配置一律放行）：
     * <ul>
     *   <li>{@code disabled} → 谁都拦；</li>
     *   <li>{@code allowlist} → 必须在 {@code dm_allowlist} 里（名单为空时也全拦：
     *       选了白名单模式却没填人，放行等于白名单形同虚设）；</li>
     *   <li>其余（open/空/拼错） → 放行，与 SDK 的 default 分支一致。</li>
     * </ul>
     *
     * @param openId 操作人 open_id（{@code ou_…}）
     */
    public boolean dmAllowed(String openId) {
        String mode = dmMode == null ? "" : dmMode.trim().toLowerCase();
        if (mode.equals("disabled")) return false;
        if (!mode.equals("allowlist")) return true;
        if (dmAllowlist.isEmpty()) return false;
        return containsIgnoreCase(dmAllowlist, openId);
    }

    /** 网页管理台基址；空串表示"由宿主按本机端口拼"。 */
    public String webBaseUrl() {
        return webBaseUrl;
    }

    /** AppLink 打开模式；空串=不套 AppLink（发裸 http 链接）。取值已归一，见 {@code normalizeAppMode}。 */
    public String webAppMode() {
        return webAppMode;
    }

    /** 给日志用：绝不打 secret。 */
    @Override
    public String toString() {
        return "ImConfig{enabled=" + enabled + ", channel=" + channel + ", appId=" + mask(appId) + ", secret=" + (appSecret.isEmpty() ? "empty" : "***")
                + ", transport=" + transport + ", dmMode=" + dmMode + ", requireMention=" + requireMention
                + ", allowlist=" + dmAllowlist.size() + "/" + groupAllowlist.size() + "}";
    }

    private static String mask(String s) {
        if (s == null || s.isEmpty()) return "empty";
        return s.length() <= 6 ? "***" : s.substring(0, 6) + "***";
    }

    // ---------- 宽松取值（任何畸形都退回默认） ----------

    private static String str(Map<String, Object> m, String k, String def) {
        Object v = m.get(k);
        if (v == null) return def;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? def : s;
    }

    private static boolean bool(Map<String, Object> m, String k, boolean def) {
        Object v = m.get(k);
        if (v == null) return def;
        if (v instanceof Boolean b) return b;
        String s = String.valueOf(v).trim().toLowerCase();
        if (s.isEmpty()) return def;
        return s.equals("1") || s.equals("true") || s.equals("yes") || s.equals("on");
    }

    private static int integer(Map<String, Object> m, String k, int def) {
        Object v = m.get(k);
        if (v == null) return def;
        if (v instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException bad) {
            return def;   // 配置写错不能崩
        }
    }

    private static List<String> list(Map<String, Object> m, String k) {
        Object v = m.get(k);
        if (v == null) return List.of();
        List<String> out = new ArrayList<>();
        if (v instanceof List<?> l) {
            for (Object o : l) if (o != null && !String.valueOf(o).isBlank()) out.add(String.valueOf(o).trim());
        } else {
            for (String s : String.valueOf(v).split("[,;\\s]+")) if (!s.isBlank()) out.add(s.trim());
        }
        return List.copyOf(out);
    }
}
