package dev.harnessj.cli.im;

import dev.harnessj.common.RepoPaths;
import dev.harnessj.common.StoreDefaults;
import dev.harnessj.common.WebDefaults;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.Part;
import dev.harnessj.schema.Seq;
import dev.harnessj.store.Session;
import dev.harnessj.store.SessionStore;

import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * IM 侧的只读视图工具（会话过滤、历史渲染、路径与数字解析）。
 *
 * <p><b>刻意复用 ServeCommand 的分页口径</b>：{@link #recentTurns} 直接调
 * {@code ServeCommand.cutTurns}。"一轮"的定义如果在 Web 与 IM 各写一份，迟早会出现
 * 同一个会话两边数出不同轮数（页面第 3 轮 = 飞书第 4 轮）——这类漂移本工程已反复吃过。
 *
 * <p>渲染口径比页面激进得多：<b>只给提问 + 最终回答 + 工具调用一行摘要</b>，
 * 思考过程与工具输出原文不进 IM。理由是设计文档 §2.4 定的"人类视图缩略、模型视图全量"，
 * 而手机屏上塞 4KB 的 observation 只会把真正要看的一轮挤走。要看全文用页面。
 */
final class ImView {

    private ImView() {
    }

    private static final DateTimeFormatter WHEN =
            DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault());

    /** 与 ServeCommand 的 isUserSession 同判据：子智能体（sub-*）是内部上下文，不露出。 */
    static List<Session> userSessions(SessionStore store, int limit) {
        List<Session> out = new ArrayList<>();
        try {
            for (Session s : store.listSessions()) {
                if (s == null || s.id() == null) continue;
                if (s.id().startsWith(dev.harnessj.common.CliDefaults.DEF_SUB_SESSION_PREFIX)) continue;
                out.add(s);
            }
        } catch (Exception bad) {
            return List.of();
        }
        // IM 列表刻意保持"最近在前"：命令行里查的是"我刚在忙哪个"。
        // 注意别再依赖 listSessions 的返回序 —— 那个已经改成用户在侧栏拖出来的自定义顺序
        // （ord 优先），两者语义不同，所以这里自己排一次。
        out.sort(Comparator.comparing((Session s) -> s.updatedAt() == null ? Instant.EPOCH : s.updatedAt())
                .reversed());
        if (limit > 0 && out.size() > limit) out = new ArrayList<>(out.subList(0, limit));
        return out;
    }

    /**
     * 取最近 {@code turns} 轮的消息（升序）。
     *
     * <p>窗口先用 {@code DEF_HISTORY_MAX_MSGS} 截短再去切轮——与页面同一做法：
     * 一个长会话可能几千条消息，全量拉进内存渲染一条聊天消息毫无意义。
     */
    static List<Message> recentTurns(SessionStore store, String sid, int turns) {
        List<Seq> win = store.pageMessages(sid, 0, WebDefaults.DEF_HISTORY_MAX_MSGS);
        if (win.isEmpty()) return List.of();
        List<Seq> cut = dev.harnessj.cli.ServeCommand.cutTurns(win, Math.max(1, turns));
        if (cut.isEmpty()) cut = win;   // 整窗不足 turns 轮：全量给（页面此时标「⤒ 上文续」，IM 直接全给）
        List<Message> out = new ArrayList<>(cut.size());
        for (Seq s : cut) if (s.message() != null) out.add(s.message());
        return out;
    }

    /** 会话内某条消息的原文（"展开全文"回源），与 /api/raw 同一读取路径。 */
    static Message rawMessage(SessionStore store, String sid, long seq) {
        if (seq < 1) return null;
        List<Seq> hit = store.pageMessages(sid, seq + 1, 1);
        if (hit.isEmpty() || hit.get(0).value() != seq) return null;
        return hit.get(0).message();
    }

    /**
     * 消息列表 → markdown。
     *
     * @param maxChars 单条正文上限（{@code WebDefaults.DEF_HISTORY_MAX_CHARS}）
     */
    static String historyMarkdown(String sid, List<Message> msgs, int turns, int maxChars) {
        StringBuilder sb = new StringBuilder();
        sb.append("### 会话 ").append(sid).append(" · 最近 ").append(turns).append(" 轮\n");
        int turn = 0;
        for (Message m : msgs) {
            if (m.role() == Message.Role.SYSTEM) continue;
            boolean observation = m.isObservation();
            if (m.role() == Message.Role.USER && !observation) {
                turn++;
                sb.append("\n**").append(turn).append(")　").append(cut(oneLine(m.text(), maxChars), maxChars)).append("**\n");
            } else if (m.role() == Message.Role.ASSISTANT) {
                String t = m.text();
                if (t != null && !t.isBlank()) sb.append("　🤖 ").append(cut(oneLine(t, maxChars), maxChars)).append("\n");
                for (Part.ToolCallPart tc : m.toolCalls()) {
                    sb.append("　　· `").append(tc.name()).append("` ")
                            .append(oneLine(tc.arguments() == null ? "" : tc.arguments(), 70)).append("\n");
                }
            }
        }
        if (sb.toString().isBlank()) return "（这几轮没有可读内容——可能全是推理与工具调用，去页面看过程）";
        sb.append("\n_工具输出原文与思考过程不在 IM 展示，需要请看 Web 页面。_");
        return sb.toString();
    }

    static String historyMarkdown(String sid, List<Message> msgs, int turns) {
        return historyMarkdown(sid, msgs, turns, WebDefaults.DEF_HISTORY_MAX_CHARS);
    }

    // ---------- 小工具 ----------

    static String oneLine(String s, int max) {
        if (s == null) return "";
        String t = s.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ').trim();
        return max > 0 && t.length() > max ? t.substring(0, max) + "…" : t;
    }

    static String cut(String s, int max) {
        if (s == null) return "";
        return max > 0 && s.length() > max ? s.substring(0, max) + "…" : s;
    }

    /**
     * 会话的<b>唯一显示名口径</b>：引擎标题优先，IM 别名退居兜底。
     *
     * <p>为什么必须 title 优先——这是「PC 端改名、飞书管理台看不到」的根因修复。旧写法是别名优先
     * （{@code blank(named) ? title : named}），而两条改名入口并不对称：
     * <ul>
     *   <li>PC 端 {@code /api/rename} 只写 {@code store.setTitle}（见 ServeCommand）；</li>
     *   <li>飞书侧 {@code ImBridge.rename} 双写（别名表 + 引擎标题）。</li>
     * </ul>
     * 于是只要某条会话在飞书里改过一次名，别名表就永远留着一个旧值，把 PC 端后续的改名
     * <b>整个遮蔽掉</b>；反方向因为双写所以看着正常——表现为「只能飞书→PC 单向同步」。
     *
     * <p>title 可以安全地当事实源，因为引擎的自动命名不会覆盖用户意图：
     * {@code AgentEngine.autoTitleFromFirstMessage} 只在标题仍是
     * {@link StoreDefaults#DEF_SESSION_TITLE} 时才用首条消息派生。也就是说 title 一旦被人改过就固定了。
     *
     * <p>别名仍保留一级兜底：会话标题为空（历史脏数据）或 IM 表里有名而引擎查不到该会话时，
     * 至少显示得出人起的名字，而不是退化成裸 sessionId。
     *
     * @param s        引擎会话，可能为 null（已被删除 / 未落库）
     * @param alias    IM 私有别名（{@code ImBindings.nameOf}），可为空串
     * @param fallback 两者都拿不到时的显示值，一般传 sessionId
     */
    static String displayTitle(Session s, String alias, String fallback) {
        String t = s == null ? null : s.title();
        if (t != null) {
            t = t.strip();
            // 仍是默认名 = 用户从没在任何一端改过标题，此时别名才是有意义的历史信息
            if (!t.isEmpty() && !StoreDefaults.DEF_SESSION_TITLE.equalsIgnoreCase(t)) return t;
        }
        if (alias != null && !alias.isBlank()) return alias.strip();
        return fallback == null ? "" : fallback;
    }

    /**
     * deadlineAt → 「还有 N 分钟」。
     *
     * <p>手机上读绝对时间戳很吃力，而"还剩 3 分钟"直接决定要不要立刻去点。
     * deadlineAt<=0 表示无截止（旧事件构造器/CLI 路径会这样填），此时如实说明而不是显示 0 分钟。
     */
    static String countdown(long deadlineAt) {
        if (deadlineAt <= 0) return "无截止";
        long left = deadlineAt - System.currentTimeMillis();
        if (left <= 0) return "已过期";
        long m = left / 60000, sec = (left % 60000) / 1000;
        return m > 0 ? ("还有 " + m + " 分 " + sec + " 秒") : ("还有 " + sec + " 秒");
    }

    static String when(Instant t) {
        return t == null ? "—" : WHEN.format(t);
    }

    static int parseInt(String raw, int def) {
        if (raw == null || raw.isBlank()) return def;
        try {
            return Integer.parseInt(raw.strip());
        } catch (NumberFormatException bad) {
            return def;
        }
    }

    /** 展开开头的 {@code ~} 并归一化；空串返回 null（与 ServeCommand.resolveWorkDirInput 同语义）。 */
    static Path expandPath(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.strip();
        s = RepoPaths.expandHome(s);   // 支持 "~/x"，配置换机器/换账号不用改
        try {
            return Path.of(s).toAbsolutePath().normalize();
        } catch (Exception bad) {
            return null;
        }
    }
}
