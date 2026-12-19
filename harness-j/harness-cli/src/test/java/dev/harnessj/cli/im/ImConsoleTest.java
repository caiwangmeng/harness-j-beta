package dev.harnessj.cli.im;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.harnessj.event.EventBus;
import dev.harnessj.im.ImConfig;
import dev.harnessj.permission.ApprovalManager;
import dev.harnessj.permission.QuestionManager;
import dev.harnessj.store.InMemorySessionStore;
import dev.harnessj.store.SessionStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * IM 网页应用（飞书侧边栏会话管理台）的后端面测试。
 *
 * <p><b>为什么值得单独测</b>：{@code /api/im} 是本需求里唯一"未启用飞书也必须能用"的入口
 * ——搜索/重命名是引擎能力，与长连接无关；而用户最需要它的时刻恰恰是"飞书还没接通、正在排障"。
 * 这条要求很容易在下一次重构里被"bridge 为 null 就早退"顺手破坏，且破了也没人发现：
 * 页面只会显示空列表，看起来像"确实没数据"。所以这里把未接入态明确钉成断言。
 *
 * <p>不起 serve、不发网络：直接构造 {@link ImMount}（{@code ImBridge} 是包私有的，测试只能
 * 通过公开入口 {@code ImMount.mount} 进得来——这本身也验证了"未启用时全部安全空转"那条约束）。
 */
class ImConsoleTest {

    private static final ObjectMapper M = new ObjectMapper();

    @TempDir
    Path dir;

    /** 最小宿主：只给 busy/默认工作区，不参与真实 run。 */
    private static final class FakeRunner implements Runner {
        @Override
        public boolean run(String sessionId, String prompt, boolean thinking) {
            return true;
        }

        @Override
        public void stop(String sessionId) {
        }

        @Override
        public boolean busy(String sessionId) {
            return false;
        }

        @Override
        public Boolean thinkingOf(String sessionId) {
            return null;
        }

        @Override
        public void setThinking(String sessionId, boolean on) {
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

    /** 未启用飞书时的空挂载（ImMount 对外的"什么都不做"形态）。 */
    private ImMount emptyMount() {
        return emptyMount(new InMemorySessionStore());
    }

    /**
     * 显式喂 {@link ImConfig#disabled()} 而不是让它去读磁盘。
     *
     * <p>不是为了省事：{@code ImMount.mount(...)} 的默认路径会去找
     * {@code self/feishu/feishu_config.json}，那台机器上正好配着飞书时本用例就会<strong>起真连接</strong>
     * ——绿灯变成"看机器心情"，是单测里最坏的一种不稳定。管理台恰恰要在"未启用"态下工作，
     * 所以这个状态必须由测试自己造出来。
     */
    private ImMount emptyMount(SessionStore store) {
        EventBus bus = new EventBus();
        return ImMount.mount(new FakeRunner(), store, bus,
                new ApprovalManager(bus), new QuestionManager(bus), dir, dir, ImConfig.disabled());
    }

    private static JsonNode node(String json) throws Exception {
        return M.readTree(json);
    }

    /**
     * 未接入飞书时管理台仍要给出会话列表 —— 这是本接口与"飞书可摘除"这条约束的关键交点。
     * 破了它，页面会在最需要排障的时候一片空白。
     */
    @Test
    void overviewWorksWithoutChannel() throws Exception {
        ImMount m = emptyMount();
        assertFalse(m.mounted(), "没配凭据就该是空挂载");
        JsonNode r = node(m.consoleOverview());
        assertTrue(r.path("ok").asBoolean(), "未接入也必须 ok：取数不依赖长连接");
        assertFalse(r.path("mounted").asBoolean());
        assertTrue(r.path("chats").isArray());
        assertEquals(0, r.path("chats").size(), "没学到任何 chat 时是空表，不是 null");
        // 别名回显在未接入时也要有：用户此刻多半正在配开发者后台的菜单
        assertEquals("new_session", r.path("meta").path("menuNew").asText());
        assertNotNull(r.path("meta").path("menuConsole").asText());
    }

    /** 会话行必须带 label/isIm/chat 三件，页面靠它们显示"IM 建的""正被哪条聊天占用"。 */
    @Test
    void sessionRowCarriesImColumns() throws Exception {
        EventBus bus = new EventBus();
        SessionStore store = new InMemorySessionStore();
        store.create("web-1", "/tmp", "mock");
        store.create("fs-abc", "/tmp", "mock");
        store.create("sub-internal", "/tmp", "mock");
        ImMount m = ImMount.mount(new FakeRunner(), store, bus,
                new ApprovalManager(bus), new QuestionManager(bus), dir, dir, ImConfig.disabled());
        JsonNode r = node(m.consoleOverview());
        boolean sawWeb = false, sawFs = false;
        for (JsonNode s : r.path("sessions")) {
            assertFalse("sub-internal".equals(s.path("id").asText()),
                    "子智能体会话不该进管理台（人能把它绑到飞书上就是错的）");
            if (s.path("id").asText().equals("web-1")) {
                sawWeb = true;
                assertFalse(s.path("isIm").asBoolean());
                assertTrue(s.path("chat").isNull(), "没被任何 chat 占用时应是 null，页面据此放开切换");
            }
            if (s.path("id").asText().equals("fs-abc")) {
                sawFs = true;
                assertTrue(s.path("isIm").asBoolean(), "fs- 前缀要标出来（IM 建的会话）");
                assertFalse(s.path("label").asText().isBlank(), "label 恒有值（回退标题/ id），页面不必判空");
            }
        }
        assertTrue(sawWeb && sawFs, "两条用户会话都该出现");
    }

    /** 标题里出现引号/换行是常态（模型写的），必须正式转义，否则整个 JSON 碎掉、页面白屏。 */
    @Test
    void titlesWithQuotesStayValidJson() throws Exception {
        EventBus bus = new EventBus();
        SessionStore store = new InMemorySessionStore();
        store.create("web-q", "/tmp", "mock");
        store.setTitle("web-q", "他说\"好\"的\n第二行 <b>");
        ImMount m = emptyMount(store);
        JsonNode r = node(m.consoleOverview());   // 读得动就说明转义没漏
        assertEquals("他说\"好\"的\n第二行 <b>", r.path("sessions").get(0).path("title").asText());
    }

    /**
     * 会话显示名必须以<b>引擎标题</b>为准，IM 别名只兜底。
     *
     * <p>回归用例：曾经四处渲染都写成「别名优先」，而两条改名入口并不对称——
     * PC 端 {@code /api/rename} 只写 {@code store.setTitle}，飞书侧才写别名表。
     * 结果只要某条会话在飞书里改过一次名，别名就永远把 PC 端后续改名遮蔽掉，
     * 症状是"页面改了名、飞书管理台不动"（而飞书→页面方向因为双写看着正常，像单向同步）。
     */
    @Test
    void titleWinsOverImAlias() {
        // ① 引擎有用户标题 → 用标题，别名不得遮蔽（本 bug 的正体）
        assertEquals("PC改的名", ImView.displayTitle(sess("s1", "PC改的名"), "飞书里的旧名", "s1"));
        // ② 仍是默认标题 = 用户从没改过 → 别名才是有效信息，不能让 "new session" 顶上
        assertEquals("飞书起的名", ImView.displayTitle(sess("s2", "new session"), "飞书起的名", "s2"));
        // ③ 没别名也没标题 → 退回 id，页面不能出现空标题
        assertEquals("s3", ImView.displayTitle(sess("s3", "   "), "", "s3"));
        // ④ 会话已被删（引擎查不到）→ 只剩别名可显示，这是使用史横条里 gone 条目的形态
        assertEquals("曾经的名字", ImView.displayTitle(null, "曾经的名字", "s4"));
        assertEquals("s5", ImView.displayTitle(null, null, "s5"));
    }

    /** 同一条会话：PC 端改名后，管理台接口返回的 label 必须跟着变（不能停在旧别名上）。 */
    @Test
    void renameFromWebReflectsInConsoleLabel() throws Exception {
        SessionStore store = new InMemorySessionStore();
        store.create("fs-rename", "/tmp", "mock");
        ImMount m = emptyMount(store);
        m.bindings().setName("fs-rename", "飞书旧名");      // 模拟"曾在飞书里改过名"，别名落表
        assertEquals("飞书旧名", labelOf(m, "fs-rename"), "默认标题阶段应显示别名");

        JsonNode r = node(m.consoleAction(M.createObjectNode()
                .put("action", "rename").put("session", "fs-rename").put("name", "页面新名")));
        assertTrue(r.path("ok").asBoolean());
        assertEquals("页面新名", labelOf(m, "fs-rename"),
                "页面改名必须立刻反映到 label——别名优先就会把它吞掉");
    }

    private static dev.harnessj.store.Session sess(String id, String title) {
        return dev.harnessj.store.Session.create(id, "/tmp", "mock").withTitle(title);
    }

    private static String labelOf(ImMount m, String sid) throws Exception {
        for (JsonNode s : node(m.consoleOverview()).path("sessions")) {
            if (sid.equals(s.path("id").asText())) return s.path("label").asText();
        }
        throw new AssertionError("管理台列表里没有这条会话: " + sid);
    }

    /** 未接入时所有"要动通道"的动作必须返回错误文案，而不是静默成功 —— 静默是最坏的失败形态。 */
    @Test
    void actionsReportUnavailableWithoutChannel() throws Exception {
        ImMount m = emptyMount();
        for (String a : new String[]{"switch", "new", "push", "nudge", "bind"}) {
            JsonNode r = node(m.consoleAction(M.createObjectNode().put("action", a)
                    .put("chat", "oc_x").put("session", "web-1").put("openId", "ou_x")));
            assertFalse(r.path("ok").asBoolean(), a + " 在未接入时必须失败");
            assertFalse(r.path("error").asText().isBlank(), a + " 必须给出原因");
        }
        // 但改名可以：它写的是引擎标题，与飞书无关
        SessionStore store = new InMemorySessionStore();
        store.create("web-r", "/tmp", "mock");
        EventBus bus = new EventBus();
        ImMount m2 = emptyMount(store);
        JsonNode ok = node(m2.consoleAction(M.createObjectNode()
                .put("action", "rename").put("session", "web-r").put("name", "新名字")));
        assertTrue(ok.path("ok").asBoolean(), "未接入也应能改名（页面主用途之一）");
        assertEquals("新名字", store.session("web-r").orElseThrow().title());
    }

    /** 畸形输入要挡下来并说清去哪儿取值；不认识的动作也不能炸成 500。 */
    @Test
    void malformedInputNeverThrows() throws Exception {
        ImMount m = emptyMount();
        assertTrue(node(m.consoleAction(M.createObjectNode().put("action", "bind")
                .put("chat", "随便什么").put("openId", ""))).path("ok").asBoolean() == false);
        JsonNode bad = node(m.consoleAction(M.createObjectNode().put("action", "没这个动作")));
        assertFalse(bad.path("ok").asBoolean());
        assertTrue(bad.path("error").asText().contains("没这个动作"), "要把原值回显出来，便于发现前端写错");
        // 改一条不存在的会话：不能写成功
        EventBus bus = new EventBus();
        ImMount m2 = emptyMount(new InMemorySessionStore());
        assertFalse(node(m2.consoleAction(M.createObjectNode()
                .put("action", "rename").put("session", "web-none").put("name", "x")))
                .path("ok").asBoolean());
    }

    /** 绑定视图（chats 段）：手工绑定之后必须立刻能在页面上看到，否则用户无法确认自己绑对了。 */
    @Test
    void chatsReflectManualBinding() throws Exception {
        ImBindings bs = ImBindings.load(dir);
        bs.rebind("oc_view1", "fs-view1");
        bs.bindOpenId("ou_view", "oc_view1");
        EventBus bus = new EventBus();
        SessionStore store = new InMemorySessionStore();
        store.create("fs-view1", "/tmp", "mock");
        ImMount m = emptyMount(store);
        m.bindOpen("ou_view2", "oc_view1");
        JsonNode r = node(m.consoleOverview());
        // 空挂载时没有 bridge，chats 走的是 bindings 投影之外的路径（ImBridge 才有），
        // 这里只验证 bindOpen 的失败面是"未接入"而不是异常，以及整体 JSON 仍自洽。
        assertTrue(r.path("ok").asBoolean());
        assertEquals("IM 通道未接入，无需绑定",
                node(m.consoleAction(M.createObjectNode().put("action", "bind")
                        .put("openId", "ou_aaaaaaaa").put("chat", "oc_bbbbbbbb")))
                        .path("error").asText());
        assertEquals("fs-view1", bs.peek("oc_view1"));
        assertTrue(bs.opensOf("oc_view1").contains("ou_view"));
    }

    /** 删除会话必须同时摘掉 IM 绑定（ServeCommand 的收尾），这里验 forget 的语义边界。 */
    @Test
    void forgetClearsBothDirections() {
        ImBindings bs = ImBindings.load(dir);
        bs.rebind("oc_del", "fs-del");
        bs.rebind("oc_del2", "fs-del");
        assertEquals(2, bs.forget("fs-del"), "两条 chat 都指向它，都要摘");
        assertNull(bs.peek("oc_del"), "正向映射要一起断掉，否则发消息还会落进已删会话");
        assertNull(bs.chatOf("fs-del"));
        assertEquals(0, bs.forget("fs-del"), "重复摘不该报错也不能虚报条数");
    }

    /**
     * 后端炸了也不能让页面拿到非 JSON。
     *
     * <p>取数是 8 秒一次的轮询：抛出去会让 fetch 直接 reject，前端只能显示"取数失败"却看不到原因。
     * 这里用动态代理造一个必炸的 store（真实成因多半是库被换掉/句柄已关）。
     */
    @Test
    void overviewDegradesToErrorJson() throws Exception {
        SessionStore bad = (SessionStore) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{SessionStore.class},
                (p, m, a) -> {
                    throw new IllegalStateException("db closed");
                });
        ImMount m = emptyMount(bad);
        JsonNode r = node(m.consoleOverview());
        assertFalse(r.path("ok").asBoolean(), "取数异常必须回 ok:false");
        assertTrue(r.path("error").asText().contains("db closed"), "要带上原因，页面才说得清：" + r);
    }

    /** 行为等同 ServeCommand 那个 lambda：出错时把异常原样交出去，由 ImConsole 兜住。 */
    @Test
    void actionNeverThrowsEither() throws Exception {
        ImMount m = emptyMount();
        JsonNode r = node(m.consoleAction(M.readTree("{\"action\":\"rename\",\"name\":\"x\"}")));
        assertFalse(r.path("ok").asBoolean());
    }
}
