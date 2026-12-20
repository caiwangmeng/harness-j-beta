package dev.harnessj.im;

/**
 * IM 通道层的内置常量（对齐 {@code dev.harnessj.probe.ProbeDefaults} 的落位习惯）。
 *
 * <p>刻意放在契约层：实现层（飞书/钉钉…）与装配层（harness-cli）都要读这些键名与阈值，
 * 写死两处必然漂移。本类零依赖、纯常量，符合 d-interface 的「纯 JDK」门禁。
 */
public final class ImDefaults {

    private ImDefaults() {
    }

    // ---------- 配置键（扁平 Map 的 key，装配层从 JSON/env 取好后交进来） ----------

    public static final String KEY_ENABLED = "enabled";
    public static final String KEY_APP_ID = "app_id";
    public static final String KEY_APP_SECRET = "app_secret";
    public static final String KEY_CHANNEL = "channel";
    public static final String KEY_TRANSPORT = "transport";
    public static final String KEY_DOMAIN = "domain";
    public static final String KEY_VERIFICATION_TOKEN = "verification_token";
    public static final String KEY_ENCRYPT_KEY = "encrypt_key";
    public static final String KEY_DM_MODE = "dm_mode";
    public static final String KEY_DM_ALLOWLIST = "dm_allowlist";
    public static final String KEY_GROUP_ALLOWLIST = "group_allowlist";
    public static final String KEY_REQUIRE_MENTION = "require_mention";
    public static final String KEY_RESPOND_TO_MENTION_ALL = "respond_to_mention_all";
    public static final String KEY_SERIALIZE_CHAT = "serialize_chat";
    public static final String KEY_HISTORY_TURNS = "history_turns";
    public static final String KEY_SESSION_LIST_LIMIT = "session_list_limit";
    public static final String KEY_PENDING_POLL_SECONDS = "pending_poll_seconds";
    /**
     * 长连接活性看门狗的告警阈值（秒）：连续这么久<b>没有任何入站事件</b>且
     * SDK 心跳循环已停，才打一条 WARN。0=关闭看门狗。
     */
    public static final String KEY_WATCHDOG_STALE_SECONDS = "watchdog_stale_seconds";
    public static final String KEY_TEXT_CHUNK_CHARS = "text_chunk_chars";
    public static final String KEY_STREAM_THROTTLE_MS = "stream_throttle_ms";
    public static final String KEY_STREAM_THROTTLE_CHARS = "stream_throttle_chars";
    public static final String KEY_STREAM_INITIAL_TEXT = "stream_initial_text";
    public static final String KEY_SHARE_WEB_SESSIONS = "share_web_sessions";
    /**
     * 是否把「单次工具调用失败」单独推一张卡片到聊天窗口。默认 <b>false</b>。
     *
     * <p>失败信息本身不丢：全量留在 trace、Web 端与模型上下文里，本轮收尾的
     * {@code ⚠️ 本轮结束} 与最终回答也照常出。这个开关管的只是"要不要为每一次工具报错
     * 单独插一条消息"——探索型任务里模型多半会自己重试掉，逐条推只会把真正要看的
     * 审批/提问挤下去（对齐设计文档 §2.4「人类视图缩略、模型视图全量」）。
     */
    public static final String KEY_PUSH_TOOL_ERROR = "push_tool_error";
    /**
     * 是否把模型的<b>生成过程</b>流式 patch 到聊天窗口（一条消息边写边改）。默认 <b>false</b>。
     *
     * <p>关掉后本轮只在收尾时推<b>一条</b>结论（最终正文 + 耗时/花费汇总）：增量文本仍然照常
     * 攒着，不丢内容，只是不在飞书里逐段刷新。理由是侧边栏/手机屏上一条会被反复改写几十次的
     * 消息既没可读性，也会持续触发开放平台的 patch 限流（表现为卡片卡在「思考中」）。
     *
     * <p>想要旧的"边生成边看"体验就设 true：那时 {@link #KEY_STREAM_THROTTLE_MS} 等节流参数才生效。
     */
    public static final String KEY_PUSH_STREAM = "push_stream";
    // 机器人自定义菜单（application.bot.menu_v6）。菜单本身在开发者后台配置，这里只管服务端如何响应。
    public static final String KEY_MENU_ENABLED = "menu_enabled";
    public static final String KEY_MENU_NEW_SESSION_KEYS = "menu_new_session_keys";
    public static final String KEY_MENU_LIST_SESSION_KEYS = "menu_list_session_keys";
    public static final String KEY_MENU_HELP_KEYS = "menu_help_keys";
    /** 菜单项「会话管理台」的事件标识别名（点开回一条侧边栏网页应用链接）。 */
    public static final String KEY_MENU_CONSOLE_KEYS = "menu_console_keys";
    /** 会话列表卡片上「打开网页管理台」的基址；留空则由 serve 用本机端口拼。 */
    public static final String KEY_WEB_BASE_URL = "web_base_url";
    /**
     * 网页应用的打开方式（AppLink 的 {@code mode}）。飞书支持 sidebar / sidebar-semi /
     * window / appCenter，不同客户端版本支持的取值不完全一样，写错只会退回普通窗口打开，
     * 因此做成可配而不是硬编码。留空 = 不套 AppLink，直接发裸 http 链接（网页/群里都能点）。
     */
    public static final String KEY_WEB_APP_MODE = "web_app_mode";

    // ---------- 环境变量兜底（排障时不想改配置文件也能临时接上） ----------

    public static final String ENV_ENABLED = "HARNESS_FEISHU";
    public static final String ENV_APP_ID = "HARNESS_FEISHU_APP_ID";
    public static final String ENV_APP_SECRET = "HARNESS_FEISHU_APP_SECRET";
    public static final String ENV_CONFIG = "HARNESS_FEISHU_CONFIG";

    // ---------- 默认值 ----------

    /** 只有一个通道实现时可不必配；写错名字会退回第一个可用实现（见 ImChannelLoader.byName）。 */
    public static final String DEF_CHANNEL = "feishu";
    /** 长连接：本机没有公网/HTTPS 域名，webhook 模式需要内网穿透，故默认走 ws。 */
    public static final String DEF_TRANSPORT = "websocket";
    /** 与 harness-h5 的 SDK 约定一致（飞书国内域名）。 */
    public static final String DEF_DOMAIN = "https://open.feishu.cn";
    /** 单聊默认放开，群聊默认不响应（{@link #KEY_REQUIRE_MENTION} 另管群里要不要 @）。 */
    public static final String DEF_DM_MODE = "open";
    /** /history 默认给的轮数：飞书没有滚动列表，一次推太多会被自动分片成刷屏消息。 */
    public static final int DEF_HISTORY_TURNS = 3;
    /** 会话列表卡片最多列几条。 */
    public static final int DEF_SESSION_LIST_LIMIT = 12;
    /**
     * 待办兜底轮询周期（秒）。PermissionAsked 只在事件流里推一次、错过不重送
     * （{@code ApprovalManager} 类注释同义），IM 侧没有 SSE 重连，只能定时扫。
     */
    public static final int DEF_PENDING_POLL_SECONDS = 45;
    /**
     * 看门狗阈值默认 900 秒（15 分钟）。
     *
     * <p>为什么取这么大：判据是"零入站 + 心跳已停"两个条件<b>同时</b>成立，
     * 阈值只需大于飞书心跳周期（约 30s）的若干倍即可确诊假死；再放大是为了
     * 避开"夜间盘挂机"这种真·无人使用的场景——那时心跳仍活，本就不会报，
     * 但留余量可防 SDK 自己短暂重连窗口被误读成故障。设 0 关闭。
     */
    public static final int DEF_WATCHDOG_STALE_SECONDS = 900;
    /** 飞书单条文本上限约 30KB，留足余量给分片与转义。 */
    public static final int DEF_TEXT_CHUNK_CHARS = 3500;
    /** 流式 patch 同一条消息的最小间隔：太密会被开放平台限流（表现为消息卡在「思考中」）。 */
    public static final int DEF_STREAM_THROTTLE_MS = 600;
    /** 流式 patch 的最小字符增量，与 {@link #DEF_STREAM_THROTTLE_MS} 二者先到先推。 */
    public static final int DEF_STREAM_THROTTLE_CHARS = 120;
    public static final String DEF_STREAM_INITIAL_TEXT = "🤔 已收到，正在处理…";
    /** 卡片里工具调用/输出的展示宽度（比 Web 端更窄：手机屏）。 */
    public static final int DEF_CARD_LINE_CHARS = 200;
    /** 审批卡片里 resource 的截断长度。 */
    public static final int DEF_CARD_RESOURCE_CHARS = 600;
    /** 审批卡片里 reason 的截断长度。 */
    public static final int DEF_CARD_REASON_CHARS = 300;
    /** 会话 id 前缀：IM 侧新建的会话在 Web 列表里要能被认出来（且与 sub-* 子会话区分）。 */
    public static final String SESSION_PREFIX = "fs-";
    /** chat→session 映射文件名（落在 .harness 数据目录，跨重启复用同一会话）。 */
    public static final String BINDING_FILE = "im-bindings.properties";

    // ---------- 机器人自定义菜单的事件标识（开发者后台里填的就是它） ----------

    /** 后台菜单项「响应动作=推送事件」的事件标识：新建会话。 */
    public static final String MENU_EVENT_NEW_SESSION = "new_session";
    /** 列出会话。 */
    public static final String MENU_EVENT_LIST_SESSIONS = "list_sessions";
    /** 帮助。 */
    public static final String MENU_EVENT_HELP = "help";
    /** 打开网页会话管理台（回一条 AppLink 侧边栏链接）。 */
    public static final String MENU_EVENT_CONSOLE = "open_console";
    /** 飞书事件名（订阅用）。 */
    public static final String EVENT_BOT_MENU = "application.bot.menu_v6";

    // ---------- 网页应用（侧边栏会话管理台） ----------

    /** 侧边栏网页应用的页面路径（相对 webDir，由 serve 静态伺服）。 */
    public static final String WEB_APP_PATH = "/im.html";
    /** AppLink 前缀：卡片/消息里的裸 http 链接只会开普通窗口，套上它才能落到侧边栏。 */
    public static final String DEF_APPLINK_PREFIX = "https://applink.feishu.cn/client/web_url/open";
    /** 默认侧边栏（半屏）模式：不打断当前聊天窗口，手机上也能用。 */
    public static final String DEF_WEB_APP_MODE = "sidebar-semi";
    /** 可选的 AppLink 打开模式（写错时飞书只退回默认窗口打开，不报错，所以要在这里做归一）。 */
    public static final String APP_MODE_SIDEBAR = "sidebar";
    public static final String APP_MODE_SIDEBAR_SEMI = "sidebar-semi";
    public static final String APP_MODE_WINDOW = "window";
    /** 大小写特殊（驼峰）：飞书文档里就是 appCenter，别顺手改成小写，会被判非法 mode。 */
    public static final String APP_MODE_APP_CENTER = "appCenter";
}

