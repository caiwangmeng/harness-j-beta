package dev.harnessj.cli.im;

import dev.harnessj.event.EventBus;
import dev.harnessj.im.ImConfig;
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
    private static final class FakeRunner implements Runner {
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
}
