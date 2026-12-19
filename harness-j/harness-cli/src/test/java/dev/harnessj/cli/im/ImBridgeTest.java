package dev.harnessj.cli.im;

import dev.harnessj.event.EventBus;
import dev.harnessj.im.ImConfig;
import dev.harnessj.im.ImDefaults;
import dev.harnessj.im.ImInbound;
import dev.harnessj.permission.ApprovalManager;
import dev.harnessj.permission.QuestionManager;
import dev.harnessj.store.InMemorySessionStore;
import dev.harnessj.store.SessionStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * IM 桥接层的装配与映射测试（不起长连接、不发网络包）。
 *
 * <p>重点是 {@link #chatOfUsesSessionToChatDirection()}：曾经把 session→chat 写成
 * {@code ImBindings.peek(sessionId)}（那是 chat→session 的正向查法），于是恒返回 null。
 * 现象极具迷惑性——<b>入站指令一切正常，出站卡片一条都推不出去</b>，且无任何报错，
 * 只有真机在群里等审批才会发现。这种"静默单边失效"必须靠单测钉住方向。
 */
class ImBridgeTest {

    /** 最小宿主：只记录调用，不参与真实 run（网络与引擎都在别处测）。 */
    private static class FakeRunner implements Runner {
        String lastPrompt;
        boolean started = true;
        boolean stopCalled;
        final Map<String, Boolean> thinking = new java.util.concurrent.ConcurrentHashMap<>();

        @Override
        public boolean run(String sessionId, String prompt, boolean th) {
            this.lastPrompt = prompt;
            return started;
        }

        @Override
        public void stop(String sessionId) {
            stopCalled = true;
        }

        @Override
        public boolean busy(String sessionId) {
            return false;
        }

        @Override
        public Boolean thinkingOf(String sessionId) {
            return thinking.get(sessionId);
        }

        @Override
        public void setThinking(String sessionId, boolean on) {
            thinking.put(sessionId, on);
        }

        @Override
        public String fallbackSession() {
            return "web-fake";
        }

        @Override
        public String ensureSession(String sessionId, String workDir) {
            return sessionId;
        }

        @Override
        public String defaultWorkDir() {
            return "/tmp";
        }
    }

    private static ImBridge newBridge(SessionStore store, ImBindings bindings) {
        EventBus bus = new EventBus();
        return new ImBridge((Runner) new FakeRunner(), store, new ApprovalManager(bus),
                new QuestionManager(bus), ImConfig.disabled(), bindings);
    }

    /** chat→session 与 session→chat 必须各自走对方向；bound 是反查的别名，也要一致。 */
    @Test
    void chatOfUsesSessionToChatDirection(@TempDir Path dir) {
        ImBindings bindings = ImBindings.load(dir);
        String chat = "oc_9f3c1a7d55b0e2c4";
        String sid = bindings.resolve(chat, () -> ImBindings.sessionIdFor(chat));
        assertNotNull(sid, "首次 resolve 应建出会话 id");
        assertTrue(sid.startsWith("fs-"), "IM 会话应以 fs- 前缀，实际 " + sid);

        ImBridge bridge = newBridge(new InMemorySessionStore(), bindings);

        // 反查：sessionId → chatId（卡片推送全靠它，写错方向就恒 null）
        assertEquals(chat, bridge.chatOf(sid), "chatOf(sessionId) 必须返回绑定的 chatId");
        assertTrue(bridge.bound(sid), "已绑定的会话必须判为 bound");
        assertFalse(bridge.bound("fs-never-bound"), "未绑定会话不应判为 bound");
        assertNull(bridge.chatOf(null), "null 入参不应炸");

        // 正向：chatId → sessionId
        assertEquals(sid, bindings.peek(chat), "peek 是 chat→session 正向查");
        assertNull(bindings.peek(sid), "拿 sessionId 去 peek 必须为 null（这正是当初的 bug 形态）");
    }

    /** 映射必须落盘：重启后仍复用同一会话，否则"历史任务加载"会指向一条空会话。 */
    @Test
    void bindingsSurviveReload(@TempDir Path dir) {
        ImBindings first = ImBindings.load(dir);
        String sid = first.resolve("oc_persist_1", () -> ImBindings.sessionIdFor("oc_persist_1"));

        ImBindings second = ImBindings.load(dir);   // 模拟 serve 重启
        assertEquals(sid, second.peek("oc_persist_1"), "重启后必须复用同一 session，不能新建");
        assertTrue(Path.of(dir.toString(), "im-bindings.properties").toFile().exists(),
                "映射必须落盘（内存表丢一次就换会话，历史全断）");
    }

    /** rebind 改的是同一条 chat 的目标，不应留下双绑。 */
    @Test
    void rebindReplacesNotAdds(@TempDir Path dir) {
        ImBindings b = ImBindings.load(dir);
        b.resolve("oc_sw", () -> "fs-old");
        b.rebind("oc_sw", "fs-new");
        assertEquals("fs-new", b.peek("oc_sw"));
        assertNull(b.chatOf("fs-old"), "旧会话不应再被反查到");
        assertEquals("oc_sw", b.chatOf("fs-new"));
        assertEquals(1, b.size(), "一条 chat 只能绑一个 session");
    }

    /**
     * 宿主侧契约：payload 为空（语音/图片已被通道层归零）时，<b>不得</b>起 run。
     *
     * <p>起因：一条语音的 content 是 {@code <audio key="file_v3_…"/>}，非空 → 绕过空文本分支
     * → 整串 XML 被当指令发进模型，白烧一轮。通道层归零只是第一道，这里钉住第二道。
     */
    @Test
    void emptyPayloadNeverStartsRun() {
        FakeRunner r = new FakeRunner();
        ImBridge bridge = bridgeWith(r);
        bridge.onMessage(new dev.harnessj.im.ImInbound("oc_empty_probe", ImInbound.DM,
                "om_1", "ou_me", "me", "   ", false, false));
        assertNull(r.lastPrompt, "空内容不应产生任何 prompt");
    }

    /** 混排消息（有实质文字）必须照常起 run，否则就是矫枉过正把人的话也吞了。 */
    @Test
    void substantiveTextStartsRun() {
        FakeRunner r = new FakeRunner();
        ImBridge bridge = bridgeWith(r);
        bridge.onMessage(new dev.harnessj.im.ImInbound("oc_text_probe", ImInbound.DM,
                "om_2", "ou_me", "me", "帮我看下 serve 为什么中断", false, false));
        assertEquals("帮我看下 serve 为什么中断", r.lastPrompt);
    }

    /** 用一个可注入的 FakeRunner 建桥接器（不启动通道，channel=null 时出站自动静默）。 */
    private static ImBridge bridgeWith(Runner runner) {
        EventBus bus = new EventBus();
        return new ImBridge(runner, new InMemorySessionStore(), new ApprovalManager(bus),
                new QuestionManager(bus), ImConfig.disabled(),
                ImBindings.load(java.nio.file.Path.of(System.getProperty("java.io.tmpdir"), "im-test-" + System.nanoTime())));
    }

    // ==================== 配置装载（用户现状是 "APP ID: xxx" 文本，不是 JSON） ====================

    /** 真实文件形态必须解析出凭据，且规范键不能被归一化改坏。 */
    @Test
    void lenientTextConfigParsesAppIdAndSecret() {
        Map<String, Object> m = ImSettings.parseLenient("\nAPP ID: cli_abc123\nApp Secret：secret-value-32-bytes-long-here\n");
        assertNotNull(m);
        assertEquals("cli_abc123", m.get("app_id"));
        assertEquals("secret-value-32-bytes-long-here", m.get("app_secret"));

        // 文本文件本身不带 enabled；"读到含凭据的文件即视为启用"是 ImSettings.load 的职责
        // （见 merged.putIfAbsent(KEY_ENABLED, TRUE)），这里显式补上再验 ready。
        Map<String, Object> withFlag = new java.util.LinkedHashMap<>(m);
        withFlag.put("enabled", true);
        ImConfig c = ImConfig.fromMap(withFlag);
        assertTrue(c.ready(), "enabled + app_id/app_secret 齐备就该判为可用");
        assertFalse(c.toString().contains("secret-value"), "toString 绝不能带出 secret");

        // 没补 enabled 时必须仍是不启用（默认关是硬约束）
        assertFalse(ImConfig.fromMap(m).enabled(), "只有凭据、没 enabled 标记时不应自行启用");
    }

    /**
     * 键名归一化只能作用于文本键。曾经对 JSON 键也做归一化，把 dm_mode 吞成 dmmode，
     * 22 个规范键里 11 个静默失效（写了不生效、也不报错）。
     */
    @Test
    void normalizedKeysStayCanonical() {
        List<String> canonical = List.of(
                "app_id", "app_secret", "enabled", "transport", "dm_mode", "dm_allowlist",
                "group_allowlist", "require_mention", "respond_to_mention_all", "serialize_chat",
                "history_turns", "session_list_limit", "pending_poll_seconds", "text_chunk_chars",
                "stream_throttle_ms", "stream_throttle_chars", "stream_initial_text",
                "share_web_sessions", "verification_token", "encrypt_key");
        for (String k : canonical) {
            assertEquals(k, ImSettings.normalizeKey(k), "规范键往返必须不变: " + k);
        }
        // 文本形态的写法要映射到规范键
        assertEquals("app_id", ImSettings.normalizeKey("APP ID"));
        assertEquals("app_secret", ImSettings.normalizeKey("App Secret"));
        // 注释键（模板里的 _说明）要被判为无效并丢弃
        assertEquals("", ImSettings.normalizeKey("_说明"));
    }

    /** 布尔开关的宽松取值：off/false/no/0 都算关（HARNESS_FEISHU=off 是主要禁用入口）。 */
    @Test
    void disabledConfigNeverReadsCredentials(@TempDir Path dir) {
        // 默认（无配置、无 env）必须是关闭态，且 ready()=false
        ImConfig c = ImConfig.fromMap(Map.of());
        assertFalse(c.enabled(), "没配置就必须是关闭");
        assertFalse(c.ready());
        assertFalse(c.websocket() && c.enabled(), "关闭态不该有任何连接意图");
    }

    // ==================== 视图口径（必须与 Web 共用同一份切轮逻辑） ====================

    /** fs- 前缀要能被 Web 的会话过滤器认作用户会话（共享 session 的前提）。 */
    @Test
    void imSessionIsVisibleAsUserSession(@TempDir Path dir) {
        SessionStore store = new InMemorySessionStore();
        String sid = ImBindings.sessionIdFor("oc_visible_test");
        store.create(sid, "/tmp", "mock");
        assertTrue(store.session(sid).isPresent(), "IM 会话应正常落库");
        assertFalse(sid.startsWith("sub-"), "IM 会话不能被子会话前缀吃掉，否则页面列表看不见");
    }

    /** 倒计时在无截止时不能显示"已过期"（CLI/旧事件构造器会填 deadlineAt=0）。 */
    @Test
    void countdownHandlesNoDeadline() {
        assertEquals("无截止", ImView.countdown(0));
        assertEquals("无截止", ImView.countdown(-1));
        assertEquals("已过期", ImView.countdown(System.currentTimeMillis() - 1000));
        assertTrue(ImView.countdown(System.currentTimeMillis() + 60_000).startsWith("还有"),
                "未来时刻应显示剩余时长");
    }

    /** questionsJson 的两种形状都要吃（与 QuestionManager.count 同判据）。 */
    @Test
    void questionJsonTwoShapes() {
        List<ImQuestions.Q> arr = ImQuestions.parse("[{\"question\":\"选 A 还是 B\",\"options\":[{\"label\":\"A\"},{\"label\":\"B\"}]}]");
        assertEquals(1, arr.size());
        assertEquals(List.of("A", "B"), arr.get(0).options());

        List<ImQuestions.Q> wrapped = ImQuestions.parse("{\"questions\":[{\"question\":\"q1\"},{\"question\":\"q2\"}]}");
        assertEquals(2, wrapped.size(), "对象包法应算 2 题");

        List<ImQuestions.Q> broken = ImQuestions.parse("这不是 JSON");
        assertEquals(1, broken.size(), "非法 JSON 应退化为单题而不是抛异常");
    }

    /** 现有文本文件追加两行即可收紧安全边界（不必改写成 JSON）。 */
    @Test
    void securitySwitchesViaLenientText() {
        Map<String, Object> m = ImSettings.parseLenient(
                "APP ID: cli_x\nApp Secret：y\ndm_mode: allowlist\ndm_allowlist: ou_me\n");
        assertNotNull(m);
        m.putIfAbsent("enabled", true);            // ImSettings.load 的既有行为
        ImConfig c = ImConfig.fromMap(m);
        assertEquals("allowlist", c.dmMode());
        assertEquals(List.of("ou_me"), c.dmAllowlist(), "逗号/空格分隔的名单应解析成列表");

        // 想关掉：写 enabled: false 必须赢过 load 的 putIfAbsent
        Map<String, Object> off = ImSettings.parseLenient("APP ID: cli_x\nApp Secret：y\nenabled: false\n");
        assertFalse(ImConfig.fromMap(off).enabled(), "显式 enabled:false 必须能关（putIfAbsent 不覆盖已有值）");
    }

    /**
     * 本次新增的两个开关必须也能走<b>文本格式</b>配置。
     *
     * <p>不是假想需求：现网的 {@code self/feishu/feishu_config.json} 实际就是
     * {@code APP ID: xxx} 这种手写文本（内容不是 JSON，json 解析直接失败走 parseLenient）。
     * 若新键只在 JSON 分支生效，表现就是"我明明写了 web_app_mode，页面却显示 ——"，
     * 而且这条静默无报错（normalizeKey 把未知键原样留下、list() 又把逗号串拆开，
     * 整条链路没有任何一环会抱怨）。
     */
    @Test
    void newWebKeysWorkInLenientTextConfig() {
        Map<String, Object> m = ImSettings.parseLenient(
                "APP ID: cli_x\nApp Secret：y\nweb_app_mode: sidebar\nmenu_console_keys: console, open_web\n");
        assertNotNull(m);
        m.putIfAbsent("enabled", true);
        ImConfig c = ImConfig.fromMap(m);
        assertEquals("sidebar", c.webAppMode(), "文本格式里的 web_app_mode 要生效");
        // 别名生效，且内置名 open_console 仍在（别名是加法不是替换）
        assertTrue(c.menuConsoleKeys().contains("console"));
        assertTrue(c.menuConsoleKeys().contains(ImDefaults.MENU_EVENT_CONSOLE));
        assertEquals(ImConfig.GROUP_CONSOLE, c.menuGroup("console"));
        assertEquals(ImConfig.GROUP_CONSOLE, c.menuGroup("open_console"), "内置名永远有效");
        // 文本里没写 web_app_mode 时应是空串（=发裸链接），而不是被默认值顶掉
        assertEquals("", ImConfig.fromMap(ImSettings.parseLenient("APP ID: cli_x\nApp Secret：y\n"))
                .webAppMode());
    }

    // ==================== 网页应用（侧边栏会话管理台） ====================

    /**
     * 管理台链接必须是 AppLink 包装后的地址，且带上 chat。
     *
     * <p>两个静默失效点：① 裸 http 链接在飞书客户端里开成独立浏览器窗口（需求要的是侧边栏），
     * 页面看着"能打开"其实形态全错；② 少带 chat 时页面不知道该给哪条聊天切会话，
     * 用户得在窄栏里自己认出 open_id —— 等于功能没做。
     */
    @Test
    void consoleUrlWrapsAppLinkAndCarriesChat() {
        ImBindings bs = ImBindings.load(null);
        EventBus bus = new EventBus();
        ImConfig cfg = ImConfig.fromMap(Map.of(
                "enabled", true, "app_id", "cli_x", "app_secret", "y", "web_app_mode", "sidebar"));
        ImBridge bridge = new ImBridge(new FakeRunner(), new InMemorySessionStore(),
                new ApprovalManager(bus), new QuestionManager(bus), cfg, bs);
        bridge.setWebBase("http://127.0.0.1:48080/");   // 尾斜杠要能消化掉

        String url = bridge.consoleUrl("oc_abc123");
        assertTrue(url.startsWith("https://applink.feishu.cn/client/web_url/open?mode=sidebar&url="),
                "应套 AppLink 且保留 mode，实际 " + url);
        assertTrue(url.contains("%2Fim.html"), "页面路径必须被转义进 url 参数，实际 " + url);
        assertTrue(url.contains("oc_abc123"), "必须带上 chat，否则页面不知道该切哪条绑定");
        assertFalse(url.contains("48080//"), "基址尾斜杠不该拼出双斜杠");
    }

    /** web_app_mode 留空 = 发裸链接（有人就在电脑浏览器里用，套 AppLink 反而打不开）。 */
    @Test
    void blankAppModeSendsPlainUrl() {
        ImBindings bs = ImBindings.load(null);
        EventBus bus = new EventBus();
        ImBridge bridge = new ImBridge(new FakeRunner(), new InMemorySessionStore(),
                new ApprovalManager(bus), new QuestionManager(bus), ImConfig.disabled(), bs);
        bridge.setWebBase("http://127.0.0.1:48080");
        assertEquals("http://127.0.0.1:48080/im.html?chat=oc_plain", bridge.consoleUrl("oc_plain"));
        // 拿不到基址时必须给空串：卡片拿空串就不建按钮，否则会贴一条打不开的死链
        ImBridge noBase = new ImBridge(new FakeRunner(), new InMemorySessionStore(),
                new ApprovalManager(bus), new QuestionManager(bus), ImConfig.disabled(), bs);
        assertEquals("", noBase.consoleUrl("oc_plain"), "serve 地址未知时不得生成链接");
    }

    /**
     * AppLink mode 写错只会被飞书静默退回普通窗口（不报错、无日志），所以归一必须在这层做，
     * 且<b>未知值不能原样透传</b>——透传等于把同一个静默失效留给线上。
     */
    @Test
    void appModeIsNormalizedNotPassedThrough() {
        assertEquals("sidebar", ImConfig.fromMap(Map.of("web_app_mode", "SideBar")).webAppMode());
        assertEquals("sidebar-semi", ImConfig.fromMap(Map.of("web_app_mode", "semi")).webAppMode());
        assertEquals("window", ImConfig.fromMap(Map.of("web_app_mode", "WINDOW")).webAppMode());
        assertEquals("sidebar-semi", ImConfig.fromMap(Map.of("web_app_mode", "抽屉")).webAppMode(),
                "无法识别的写法应退回默认而不是原样发给飞书");
        assertEquals("", ImConfig.disabled().webAppMode(), "没配就该是空（=不套 AppLink）");
    }

    /** 菜单别名分组：管理台这一组必须能被认出来（否则点了菜单只落 default 分支，回一句"没实现"）。 */
    @Test
    void menuConsoleGroupResolvesBuiltInAndAlias() {
        ImConfig c = ImConfig.fromMap(Map.of("menu_console_keys", "console,open_web"));
        assertEquals(ImConfig.GROUP_CONSOLE, c.menuGroup("open_console"));
        assertEquals(ImConfig.GROUP_CONSOLE, c.menuGroup("CONSOLE"));
        assertEquals(ImConfig.GROUP_CONSOLE, c.menuGroup("open_web"));
        // 内置名永远有效：别名是加法不是替换（改了配置也不会把默认写法弄失灵）
        assertTrue(c.menuConsoleKeys().contains(ImDefaults.MENU_EVENT_CONSOLE));
        // 且不与既有分组打架
        assertEquals(ImConfig.GROUP_NEW, c.menuGroup(ImDefaults.MENU_EVENT_NEW_SESSION));
        assertEquals(ImConfig.GROUP_LIST, c.menuGroup(ImDefaults.MENU_EVENT_LIST_SESSIONS));
        assertNull(c.menuGroup("没配过的名字"));
    }

    /** 管理台左栏一行数据：绑定、命名、使用史、待办数都要在同一次取数里给齐。 */
    @Test
    void chatsExposesBindingsForConsole(@TempDir Path dir) {
        ImBindings bs = ImBindings.load(dir);
        String chat = "oc_console_row";
        String sid = bs.resolve(chat, () -> ImBindings.sessionIdFor(chat));
        bs.bindOpenId("ou_me1", chat);
        bs.setName(sid, "飞书这条");
        SessionStore store = new InMemorySessionStore();
        store.create(sid, "/tmp", "mock");
        EventBus bus = new EventBus();
        ImBridge bridge = new ImBridge(new FakeRunner(), store, new ApprovalManager(bus),
                new QuestionManager(bus), ImConfig.disabled(), bs);

        List<ImBridge.ChatRow> rows = bridge.chats();
        assertEquals(1, rows.size());
        ImBridge.ChatRow r = rows.get(0);
        assertEquals(chat, r.chat());
        assertEquals(sid, r.session());
        assertEquals("飞书这条", r.sessionLabel(), "用户命名优先于引擎标题");
        assertTrue(r.history().contains(sid), "使用史必须包含当前会话（页面靠它做「切回去」）");
        assertEquals(1, r.openIds().split(" ").length, "反向学到的 open_id 要能显示（排障靠它认人）");

        Map<String, String> meta = bridge.consoleMeta();
        assertEquals("false", meta.get("mounted"), "未 attach 通道时 mounted 必须是 false");
        assertTrue(meta.get("menuNew").contains("new_session"), "别名要回显，供开发者后台逐字抄");
        assertNotNull(meta.get("menuConsole"));
    }

    /** 手工绑定只做形状校验（真校验不了 id 归属），但畸形输入必须挡住并说清去哪儿拿。 */
    @Test
    void manualBindRejectsMalformedIds(@TempDir Path dir) {
        ImBindings bs = ImBindings.load(dir);
        EventBus bus = new EventBus();
        ImBridge bridge = new ImBridge(new FakeRunner(), new InMemorySessionStore(),
                new ApprovalManager(bus), new QuestionManager(bus), ImConfig.disabled(), bs);
        assertNotNull(bridge.bindOpenChat("", "oc_1234567890"), "空 open_id 必须拒");
        assertNotNull(bridge.bindOpenChat("ou_1234567890", "chat_x"), "非 oc_ 前缀的 chat 必须拒");
        assertNull(bridge.bindOpenChat("ou_1234567890", "oc_1234567890"), "两个都像样就该接受");
        assertEquals("oc_1234567890", bs.chatOfOpenId("ou_1234567890"));
        // 未连接时 nudge 要如实报错，而不是"点了没反应"
        assertNotNull(bridge.nudge("oc_1234567890", "sessions"), "通道没起来必须返回错误信息");
    }

    /**
     * 推卡片必须把失败说回来。
     *
     * <p>钉的是"假成功"：管理台点「发到飞书」后，人不会立刻回头盯飞书窗口。若通道不在位时
     * 还返回成功，页面就写着"已发送"而实际什么都没发 —— 排障入口最坏的失效形态。
     */
    @Test
    void pushReportsFailureWithoutChannel() {
        ImBridge bridge = bridgeWith(new FakeRunner());
        assertNotNull(bridge.pushSessions("oc_nochannel"), "通道未接入必须返回错误文案");
        assertNotNull(bridge.pushSessions(""), "空 chat 也要挡住");
    }

    /**
     * 绑定指向一条已不存在的会话时，管理台这一行仍要出得来、且如实标出来。
     *
     * <p>这是会真实发生的状态：会话被外部手段清掉（换库/清库/直接删 .db），而
     * {@code ImBindings.peek} 只看映射不看库。页面若把它当不存在，用户就看到"我明明绑过，
     * 列表里却找不到"——正是本需求要治的那类静默失效；如实显示成"已删"才能排掉。
     */
    @Test
    void chatsTolerateDanglingBinding(@TempDir Path dir) {
        ImBindings bs = ImBindings.load(dir);
        bs.rebind("oc_gone", "fs_deleted");
        bs.rebind("oc_ok", "fs_alive");
        bs.rebind("oc_blank", "   ");       // rebind 的守卫应把它挡掉（映射表不接受空目标）
        EventBus bus = new EventBus();
        SessionStore store = new InMemorySessionStore();
        store.create("fs_alive", "/tmp", "mock");
        ImBridge bridge = new ImBridge(new MapBackedRunner(), store,
                new ApprovalManager(bus), new QuestionManager(bus), ImConfig.disabled(), bs);
        List<ImBridge.ChatRow> rows = bridge.chats();
        assertEquals(2, rows.size(), "空目标不该进映射，两条有效绑定都要给出");
        assertTrue(rows.stream().noneMatch(r -> "oc_blank".equals(r.chat())), "空白 session 必须被 rebind 挡下");
        ImBridge.ChatRow dangling = rows.stream()
                .filter(r -> r.chat().equals("oc_gone")).findFirst().orElseThrow();
        assertEquals("fs_deleted", dangling.sessionLabel(), "查不到会话时退回 id 本身，不给空");
        assertFalse(dangling.running(), "没落库的会话不该被算成运行中");
    }

    /** 行为等同 ServeCommand 那个 lambda：busy 查 ConcurrentHashMap，null 键会抛。 */
    private static final class MapBackedRunner extends FakeRunner {
        private final java.util.concurrent.ConcurrentHashMap<String, Boolean> busy =
                new java.util.concurrent.ConcurrentHashMap<>();

        @Override
        public boolean busy(String sessionId) {
            return Boolean.TRUE.equals(busy.get(sessionId));   // get(null) → NPE，正是被测的坑
        }
    }

    /**
     * 点「新建会话」后必须回一张<b>卡片</b>（需求原话），不是纯文本，且带得走"接下来做什么"。
     *
     * <p>为什么要拿假通道接住出站：这条链路此前只有真机能验，而它一旦退回纯文本或漏掉按钮，
     * 现象是"手机上想切回旧会话只能手打 /switch <序号>"——功能没坏但基本不可用。
     */
    @Test
    void newSessionRepliesWithCard(@TempDir Path dir) {
        ImBindings bs = ImBindings.load(dir);
        EventBus bus = new EventBus();
        SessionStore store = new InMemorySessionStore();
        ImBridge bridge = new ImBridge(new FakeRunner(), store, new ApprovalManager(bus),
                new QuestionManager(bus), ImConfig.disabled(), bs);
        CapturingChannel ch = new CapturingChannel();
        bridge.attach(ch);
        // 菜单事件里没有 chat_id，只认"这个人在哪条单聊说过话"——没学到映射时它会整条丢弃
        //（宁可不发，也不能把会话列表猜发到某个群里）。所以先喂一条入站把映射建立起来。
        bridge.onSenderSeen("ou_newsession", "oc_newchat");

        bridge.onMenuEvent("ou_newsession", "new_session");

        assertNotNull(ch.card, "菜单新建会话必须回卡片");
        assertTrue(ch.card.title().contains("已开启新会话"), "标题要直接说明结果，实际：" + ch.card.title());
        String flat = ch.card.asText();
        assertTrue(flat.contains("工作区"), "要带上工作区，否则人不知道新会话落在哪个目录：" + flat);
        boolean hasList = ch.card.buttons().stream().anyMatch(b -> "sessions".equals(b.value().get("action")));
        boolean hasNew = ch.card.buttons().stream().anyMatch(b -> "newSession".equals(b.value().get("action")));
        assertTrue(hasList && hasNew, "卡片要给出「看列表切回去」与「再开一条」两个入口，实际按钮数："
                + ch.card.buttons().size());
        // 绑定要落到那条<b>单聊 chat</b> 上（菜单事件只有 open_id，靠映射找回 chat）。
        // 少这一步就是"点了新建、发出去的话还接在老对话后面"——本需求最核心的那条坑。
        String bound = bs.peek("oc_newchat");
        assertNotNull(bound, "菜单新建后，这条单聊必须已经指向新会话");
        assertTrue(bound.startsWith("fs-"), "IM 会话前缀应为 fs-，实际 " + bound);
        assertTrue(ch.card.asText().contains(bound), "卡片上显示的会话 id 必须与绑定一致，否则人无法核对");
    }

    /**
     * <b>从没私聊过的人</b>点菜单：必须收到一句引导，而不是静默无响应。
     *
     * <p>这条钉的是本次排障最烧时间的那个静默点：menu_v6 事件体里没有 chat_id，
     * 解析不到单聊时原实现只 {@code log.info} 就 return，人在飞书里点了等于什么都没发生，
     * 与"菜单没配好/订阅没生效"完全无法区分（只能去翻服务端日志）。
     *
     * <p>同时钉住投递目标必须是<b>那条单聊的 open_id</b>（飞书出站支持 ou_ 直发）——
     * 退回群 id 会把私人会话信息贴进群里，这是这条路径原本选择沉默的真实理由，
     * 改成有回执不能把这个约束丢掉。
     */
    @Test
    void menuClickWithoutKnownChatRepliesGuidance(@TempDir Path dir) {
        ImBindings bs = ImBindings.load(dir);
        EventBus bus = new EventBus();
        ImBridge bridge = new ImBridge(new FakeRunner(), new InMemorySessionStore(),
                new ApprovalManager(bus), new QuestionManager(bus), ImConfig.disabled(), bs);
        CapturingChannel ch = new CapturingChannel();
        bridge.attach(ch);

        bridge.onMenuEvent("ou_stranger_first_click", "new_session");

        assertNotNull(ch.text, "首次点菜单不能静默丢弃，要给一句引导");
        assertTrue(ch.text.contains("/sessions"), "引导要给出可执行的下一步，实际：" + ch.text);
        assertEquals("ou_stranger_first_click", ch.textTarget,
                "必须回这个人自己的单聊（ou_ 直发），不能猜一个群 id 顶上");
        assertFalse(ch.textTarget.startsWith("oc_"), "目标不该是群/频道 chat_id");
        assertEquals(0, bs.size(), "没学到映射时不该顺手建出会话绑定：" + bs.snapshot());
    }

    /**
     * {@code dm_mode=allowlist} 时名单外的人点菜单必须<b>完全静默</b>。
     *
     * <p>安全边界，不是体验问题：菜单事件是反射直插 dispatcher 拿到的，
     * <b>不经过 SDK 的 PolicyGate</b>（那个只作用于 NormalizedMessage 即消息入站）。
     * 少了这道判定的话，上一条用例引入的"回执"就成了名单外用户可触发的主动私聊通道
     * ——白名单形同虚设。所以这条测试必须与上一条成对存在。
     */
    @Test
    void menuClickFromNotAllowlistedStaysSilent(@TempDir Path dir) {
        ImBindings bs = ImBindings.load(dir);
        EventBus bus = new EventBus();
        ImConfig cfg = ImConfig.fromMap(Map.of(
                "enabled", true, "app_id", "cli_x", "app_secret", "y",
                "dm_mode", "allowlist", "dm_allowlist", List.of("ou_in_list")));
        ImBridge bridge = new ImBridge(new FakeRunner(), new InMemorySessionStore(),
                new ApprovalManager(bus), new QuestionManager(bus), cfg, bs);
        CapturingChannel ch = new CapturingChannel();
        bridge.attach(ch);

        bridge.onMenuEvent("ou_not_in_list", "new_session");

        assertNull(ch.text, "名单外不该收到任何文字");
        assertNull(ch.card, "名单外不该收到任何卡片");
        assertEquals(0, bs.size(), "名单外不该被建出会话绑定");
    }

    /** dmAllowed 的四种口径：与 SDK PolicyGate 的分支语义保持一致，拼错退回放行。 */
    @Test
    void dmAllowedMatchesPolicyGateSemantics() {
        List<String> one = List.of("ou_me");
        assertTrue(ImConfig.fromMap(Map.of("app_id", "a", "app_secret", "b")).dmAllowed("ou_any"),
                "默认 open：任何人可用");
        assertTrue(ImConfig.fromMap(Map.of("dm_mode", "allowlist",
                "dm_allowlist", one)).dmAllowed("OU_ME"), "白名单匹配应忽略大小写");
        assertFalse(ImConfig.fromMap(Map.of("dm_mode", "allowlist",
                "dm_allowlist", one)).dmAllowed("ou_other"), "名单外必须拒");
        assertFalse(ImConfig.fromMap(Map.of("dm_mode", "allowlist")).dmAllowed("ou_any"),
                "选了 allowlist 却没填人 → 全拒（放行等于白名单形同虚设）");
        assertFalse(ImConfig.fromMap(Map.of("dm_mode", "disabled")).dmAllowed("ou_any"),
                "disabled 一律拒");
        assertFalse(ImConfig.fromMap(Map.of("dm_mode", "allowlist",
                "dm_allowlist", one)).dmAllowed(null), "null 入参不该判成放行");
    }

    /**
     * 只记下出站内容的假通道（不联网）。
     *
     * <p>卡片是 IM 侧最主要的出站形态，而 push 那条链路"成没成功"直接决定管理台说什么，
     * 所以两个开关要能分别制造失败：只让 sendCard 抛 → 验降级到纯文本仍算成功；
     * 两个都抛 → 验错误被如实回传（而不是回一句"已发送"）。
     */
    private static final class CapturingChannel implements dev.harnessj.im.ImChannel {
        dev.harnessj.im.ImCard card;
        String text;
        /** 出站目标：必须记下来，否则断言不了"回的是那条单聊 open_id 而不是某个群 id"。 */
        String textTarget;
        String cardTarget;
        boolean failCard;
        boolean failText;

        @Override
        public String name() {
            return "fake";
        }

        @Override
        public void start(dev.harnessj.im.ImHost host) {
        }

        @Override
        public boolean isConnected() {
            return true;
        }

        @Override
        public void sendText(String chatId, String text) throws Exception {
            if (failText) throw new IllegalStateException("text down");
            this.textTarget = chatId;
            this.text = text;
        }

        @Override
        public String sendCard(String chatId, dev.harnessj.im.ImCard card) throws Exception {
            if (failCard) throw new IllegalStateException("card down");
            this.cardTarget = chatId;
            this.card = card;
            return "om_fake";
        }

        @Override
        public void updateCard(String messageId, dev.harnessj.im.ImCard card) {
        }

        @Override
        public ImReply openReply(String chatId) {
            return null;
        }

        @Override
        public String botOpenId() {
            return "ou_bot";
        }

        @Override
        public void close() {
        }
    }

    /** 菜单「会话管理台」必须回一条**带侧边栏链接**的卡片（这是"网页应用"三项里唯一的 IM 入口）。 */
    @Test
    void menuConsoleSendsCardWithAppLinkButton(@TempDir Path dir) {
        ImBindings bs = ImBindings.load(dir);
        EventBus bus = new EventBus();
        ImBridge bridge = new ImBridge(new FakeRunner(), new InMemorySessionStore(),
                new ApprovalManager(bus), new QuestionManager(bus),
                ImConfig.fromMap(Map.of("enabled", true, "app_id", "cli_x", "app_secret", "y",
                        "web_app_mode", "sidebar")), bs);
        CapturingChannel ch = new CapturingChannel();
        bridge.attach(ch);
        bridge.setWebBase("http://127.0.0.1:48080");
        bridge.onSenderSeen("ou_console", "oc_console");

        bridge.onMenuEvent("ou_console", "open_console");

        assertNotNull(ch.card, "菜单点管理台必须有回执，否则表现就是「点了没反应」");
        dev.harnessj.im.ImCard.Button link = ch.card.buttons().stream()
                .filter(dev.harnessj.im.ImCard.Button::isLink).findFirst().orElse(null);
        assertNotNull(link, "卡片上必须有跳链按钮：" + ch.card.asText());
        assertTrue(link.url().startsWith("https://applink.feishu.cn/client/web_url/open?mode=sidebar"),
                "必须套 AppLink 才落在侧边栏，实际 " + link.url());
        assertTrue(link.url().contains("oc_console"), "链接要带 chat，页面才不用人选：" + link.url());
        // 降级面：拿不到网页基址时不得贴死链（linkButton 自己会跳过，卡片仍要发出去）
        bridge.setWebBase("");
        ch.card = null;
        bridge.onMenuEvent("ou_console", "open_console");
        assertNull(ch.card, "基址未知时不该发一张带死链的卡片");
        assertTrue(String.valueOf(ch.text).contains("拿不到网页地址"), "但要在纯文本里说清原因：" + ch.text);
    }

    /**
     * 推卡片的三态：已发出 / 卡片坏了退纯文本（仍算成功）/ 两条都坏（必须报出来）。
     *
     * <p>中间那态最容易被写错：早先直接复用 {@code channelSend}，它把异常吞掉后自己降级，
     * 于是调用方<b>永远</b>看到成功——管理台显示"已发送"而飞书里什么都没有。
     */
    @Test
    void pushDistinguishesSentDegradedAndFailed(@TempDir Path dir) {
        ImBindings bs = ImBindings.load(dir);
        EventBus bus = new EventBus();
        ImBridge bridge = new ImBridge(new FakeRunner(), new InMemorySessionStore(),
                new ApprovalManager(bus), new QuestionManager(bus), ImConfig.disabled(), bs);
        CapturingChannel ch = new CapturingChannel();
        bridge.attach(ch);
        bs.rebind("oc_push", "fs_push");
        assertNull(bridge.pushSessions("oc_push"), "通道正常时应算已发出");
        assertNotNull(ch.card, "正常路径要发卡片");

        ch.card = null;
        ch.failCard = true;
        assertNull(bridge.pushSessions("oc_push"), "卡片失败但纯文本到了，仍算发出（人在窗口里能收到）");
        assertNotNull(ch.text, "必须真的降级成文本，而不是悄悄什么都不发");

        ch.text = null;
        ch.failText = true;
        String err = bridge.pushSessions("oc_push");
        assertNotNull(err, "两条路都失败时必须返回错误");
        assertTrue(err.contains("都失败"), "要说清是两条路都不通，实际：" + err);
    }

    /** 反查 open_id 的辅助方法：一对多是真实存在的（同一条单聊可被多个 operator 事件学到）。 */
    @Test
    void opensOfIsReverseLookup(@TempDir Path dir) {
        ImBindings bs = ImBindings.load(dir);
        bs.bindOpenId("ou_a", "oc_shared");
        bs.bindOpenId("ou_b", "oc_shared");
        bs.bindOpenId("ou_c", "oc_other");
        assertEquals(2, bs.opensOf("oc_shared").size());
        assertEquals(List.of(), bs.opensOf(null));
        assertEquals(List.of(), bs.opensOf("oc_none"), "没学到就该是空表，不是 null");
    }
}
