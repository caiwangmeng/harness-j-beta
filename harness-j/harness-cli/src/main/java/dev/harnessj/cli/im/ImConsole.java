package dev.harnessj.cli.im;

import com.fasterxml.jackson.databind.JsonNode;
import dev.harnessj.common.CliDefaults;
import dev.harnessj.im.ImDefaults;
import dev.harnessj.permission.ApprovalManager;
import dev.harnessj.permission.QuestionManager;
import dev.harnessj.store.Session;
import dev.harnessj.store.SessionStore;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * IM 网页应用（飞书侧边栏会话管理台）的后端面：{@code GET/POST /api/im} 的读写。
 *
 * <p><b>为什么单独一个类而不是写在 ServeCommand 里</b>：ServeCommand 中的 IM 代码必须保持
 * "删掉挂载点即彻底摘除"（CR-11.3）。把上百行 JSON 渲染写进核心文件，摘飞书时就得在核心文件里
 * 做外科手术，摘不干净还会留下悬空引用 —— 正是这条约束要拦的事。本类与 ImBridge/ImBindings
 * 同层，未启用飞书时它只是"没人调的一个类"。
 *
 * <p><b>为什么未启用飞书也要能用</b>：搜索/重命名是引擎能力，不依赖长连接；而用户最需要这个
 * 页面的时刻，恰恰是"飞书还没接通、正在排障"的时候。所以取数只依赖 {@link SessionStore} +
 * {@link ImBindings}（未接入时是空表）；涉及通道的动作（切会话/推卡片）才要求 bridge 存在，
 * 并由 {@link ImMount} 返回明确错误文案而不是静默无响应。
 *
 * <p>刻意不做的事：<b>不在这里起 run</b>。发起一轮的唯一入口是 {@code /api/run}
 * （同会话单 run 的 busy 表在那儿），开第二条路等于把那条约束复制成两份实现。
 */
final class ImConsole {

    private static final dev.harnessj.log.Log log = dev.harnessj.log.Logs.get(ImConsole.class);

    private static final String OK = "{\"ok\":true}";

    private final ImMount mount;
    private final SessionStore store;
    private final ApprovalManager approvals;
    private final QuestionManager questions;
    private final Runner runner;

    ImConsole(ImMount mount, SessionStore store, ApprovalManager approvals,
              QuestionManager questions, Runner runner) {
        this.mount = mount;
        this.store = store;
        this.approvals = approvals;
        this.questions = questions;
        this.runner = runner;
    }

    // ==================== GET ====================

    /**
     * 管理台一屏数据：{@code {ok, mounted, meta:{…}, chats:[…], sessions:[…]}}。
     *
     * <p>三件事在后端拼好，而不是让前端各拉一个接口再合并：合并规则（谁的标题优先、哪条 chat
     * 占着哪个会话）只要有两份实现就必然漂移；而"以 chat 为轴"的那份排序需要 busy 与待办计数，
     * 只有这里拿得到。
     */
    String overviewJson() {
        try {
            return overviewBody();
        } catch (Throwable t) {
            // 页面每 8 秒轮询一次这里。抛出去等于让 fetch 直接 reject，前端只能显示"取数失败"
            // 却看不到原因；回一段带 error 的 JSON 才能把"为什么没数据"说到人眼前。
            log.warn("IM 管理台取数异常: {}", t.toString());
            return "{\"ok\":false,\"mounted\":false,\"error\":" + str(t.getClass().getSimpleName()
                    + ": " + (t.getMessage() == null ? "" : t.getMessage())) + "}";
        }
    }

    private String overviewBody() {
        if (!ready()) {
            // mount 之前被打到（serve 启动窗口内）：如实说明，别抛出去变成 500 空白页。
            return "{\"ok\":false,\"mounted\":false,\"error\":\"IM 装配尚未完成\"}";
        }
        Map<String, Integer> waitA = approvals.counts();
        Map<String, Integer> waitQ = questions.counts();
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"mounted\":").append(mount.mounted());
        sb.append(",\"meta\":{");
        boolean first = true;
        for (Map.Entry<String, String> e : mount.consoleMeta().entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append(str(e.getKey())).append(':').append(str(e.getValue()));
        }
        sb.append("},\"chats\":[");
        first = true;
        for (ImBridge.ChatRow r : mount.chats()) {
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"chat\":").append(str(r.chat()))
                    .append(",\"brief\":").append(str(r.chatBrief()))
                    .append(",\"session\":").append(str(r.session()))
                    .append(",\"label\":").append(str(r.sessionLabel()))
                    .append(",\"lastActive\":").append(str(r.lastActive()))
                    .append(",\"running\":").append(r.running())
                    .append(",\"waiting\":").append(r.waiting())
                    .append(",\"opens\":").append(opens(r.openIds()))
                    .append(",\"history\":").append(history(r.history()))
                    .append('}');
        }
        sb.append("],\"sessions\":[");
        first = true;
        for (Session s : store.listSessions()) {
            // 子智能体会话（sub-*）不进管理台：它不是"人能切过去的一条聊天"，
            // 露出来只会让人误以为可以把它绑到飞书上（判据与 Web 侧栏同源，见 CliDefaults）。
            if (s == null || s.id() == null || s.id().startsWith(CliDefaults.DEF_SUB_SESSION_PREFIX)) continue;
            if (!first) sb.append(',');
            first = false;
            String bound = mount.chatOf(s.id());
            // 显示名口径见 ImView.displayTitle：title 优先，IM 别名只兜底，
            // 否则 PC 端 /api/rename 只写 title、改完在这里永远看不见。
            String shown = ImView.displayTitle(s, mount.nameOf(s.id()), s.id());
            sb.append("{\"id\":").append(str(s.id()))
                    .append(",\"title\":").append(str(s.title()))
                    .append(",\"label\":").append(str(shown))
                    .append(",\"isIm\":").append(s.id().startsWith(ImDefaults.SESSION_PREFIX))
                    // 字段名 turns 保留（管理台 JSON 契约，改名要两端同发版），但它记的是<b>模型步数</b>
                    // 而非轮次 —— 见 Session#turns 注释。前端渲染时请标「步数」。
                    .append(",\"turns\":").append(s.turns())
                    .append(",\"cost\":").append(String.format(java.util.Locale.ROOT, "%.4f", s.totalCost()))
                    .append(",\"workdir\":").append(str(s.workDir()))
                    .append(",\"updated\":").append(str(String.valueOf(s.updatedAt())))
                    .append(",\"busy\":").append(runner.busy(s.id()))
                    .append(",\"waiting\":").append(
                            waitA.getOrDefault(s.id(), 0) + waitQ.getOrDefault(s.id(), 0))
                    .append(",\"chat\":").append(bound == null ? "null" : str(bound))
                    .append(",\"chatBrief\":").append(bound == null ? "null"
                            : str(ImBindings.briefId(bound)))
                    .append('}');
        }
        return sb.append("]}").toString();
    }

    /** 一条 chat 用过的会话（含已删除的：标 gone 而不是偷偷滤掉——列表缺条目是最难自查的失效）。 */
    private String history(List<String> ids) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < ids.size(); i++) {
            String sid = ids.get(i);
            if (i > 0) sb.append(',');
            Session s = store.session(sid).orElse(null);
            // 同一套显示名口径（title 优先）。已删除的会话 s==null，此时只剩 IM 别名可显示，
            // displayTitle 会自己退到别名——不能因为"引擎查不到"就显示成裸 id。
            sb.append("{\"id\":").append(str(sid))
                    .append(",\"label\":").append(str(ImView.displayTitle(s, mount.nameOf(sid), sid)))
                    // 同上：键名 turns 是模型步数（见 Session#turns），不是轮次
                    .append(",\"turns\":").append(s == null ? 0 : s.turns())
                    .append(",\"gone\":").append(s == null)
                    .append('}');
        }
        return sb.append(']').toString();
    }

    /** open_id 缩略串 → JSON 数组（bridge 侧已缩略成空格分隔；空串给空数组而不是 {@code [""]}）。 */
    private static String opens(String joined) {
        List<String> l = new ArrayList<>();
        if (joined != null && !joined.isBlank()) {
            for (String s : joined.trim().split("\\s+")) if (!s.isBlank()) l.add(s);
        }
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < l.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(str(l.get(i)));
        }
        return sb.append(']').toString();
    }

    // ==================== POST ====================

    /**
     * 动作分派。返回 JSON 文本（含 {@code ok}/{@code error}），<b>永不抛</b> ——
     * 管理台任何失败都该在页面上说一句人话，而不是变成一个空白 500。
     *
     * <p>{@code rename} 是唯一"通道没起来也照样做事"的动作：改名写的是引擎标题，与飞书无关；
     * bridge 在时顺带把 IM 侧命名一起写（两处必须一起改，否则飞书显示 A、页面显示 B）。
     */
    String actionJson(JsonNode b) {
        if (!ready()) return err("IM 装配尚未完成");
        String action = b.path("action").asText("");
        String chat = b.path("chat").asText("");
        String sid = b.path("session").asText("");
        try {
            switch (action) {
                case "switch" -> {
                    String err = mount.switchSession(chat, sid);
                    log.info("IM 管理台切会话 chat={} target={} err={}",
                            ImBindings.briefId(chat), sid, err == null ? "-" : err);
                    return err == null ? OK : err(err);
                }
                case "new" -> {
                    // 空 chat 时必须先挡：newSessionFromWeb 会真的建出一条会话，
                    // 而 bindings.rebind(空) 是静默 return —— 结果是"接口说成功了，会话却没绑上"，
                    // 变成一条谁也不指向的孤儿会话（fs-* 前缀，还会出现在 Web 列表里）。
                    if (chat.isBlank()) return err("缺少 chat（先在左栏选一条聊天，或手工绑定）");
                    String created = mount.newSession(chat, b.path("workdir").asText(""));
                    if (created == null) return err("IM 通道未接入，无法新建并绑定");
                    log.info("IM 管理台新建会话 chat={} → session={}", ImBindings.briefId(chat), created);
                    return "{\"ok\":true,\"session\":" + str(created) + "}";
                }
                case "rename" -> {
                    String name = b.path("name").asText("").strip();
                    if (name.isEmpty()) return err("名称不能为空");
                    if (name.length() > 120) name = name.substring(0, 120);
                    if (store.session(sid).isEmpty()) return err("会话不存在");
                    if (mount.mounted()) mount.renameIfMounted(sid, name);
                    else store.setTitle(sid, name);
                    return "{\"ok\":true,\"session\":" + str(sid) + ",\"name\":" + str(name) + "}";
                }
                case "push" -> {
                    if (chat.isBlank()) return err("缺少 chat");
                    String e = mount.pushSessions(chat);
                    log.info("IM 管理台推会话卡片 chat={} err={}", ImBindings.briefId(chat), e == null ? "-" : e);
                    return e == null ? OK : err(e);
                }
                case "nudge" -> {
                    String e = mount.nudge(chat, b.path("what").asText(""));
                    return e == null ? OK : err(e);
                }
                case "bind" -> {
                    String e = mount.bindOpen(b.path("openId").asText(""), chat);
                    return e == null ? OK : err(e);
                }
                case "unbind" -> {
                    if (sid.isBlank()) return err("缺少会话 id");
                    int n = mount.forgetSession(sid);
                    log.info("IM 管理台解绑会话 session={} 摘掉 {} 条 chat", sid, n);
                    return "{\"ok\":true,\"freed\":" + n + "}";
                }
                default -> {
                    // 空 action（前端漏传/畸形体）与拼错动作分开说：前者多半是页面 bug，
                    // 把支持的动作列出来，人一眼就能看出是名字写错了而不是接口坏了。
                    if (action.isEmpty()) {
                        return err("缺少 action（支持 switch/new/rename/push/nudge/bind/unbind）");
                    }
                    return err("不认识的动作 " + action + "（支持 switch/new/rename/push/nudge/bind/unbind）");
                }
            }
        } catch (Throwable t) {
            // 绝不让按钮变成 500：把异常原文回给页面，人才有机会把它整句贴回来排障。
            log.warn("IM 管理台动作异常 action={} chat={}: {}", action, ImBindings.briefId(chat), t.toString());
            return err(t.getClass().getSimpleName() + ": " + (t.getMessage() == null ? "" : t.getMessage()));
        }
    }

    private static String err(String msg) {
        return "{\"ok\":false,\"error\":" + str(msg) + "}";
    }

    /** 装配参数齐不齐（{@link ImMount#mount} 会先把这四个记下来，见那里的注释）。 */
    private boolean ready() {
        return mount != null && store != null && approvals != null && questions != null && runner != null;
    }

    /** JSON 字符串字面量（正式转义）。会话标题里出现引号/换行是常态，手写 esc 会漏。 */
    private static String str(String s) {
        try {
            return JSON.writeValueAsString(s == null ? "" : s);
        } catch (Exception bad) {
            return "\"\"";
        }
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();
}
