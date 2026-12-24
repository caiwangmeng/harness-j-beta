package dev.harnessj.cli;

import dev.harnessj.common.WebDefaults;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.Part;
import dev.harnessj.schema.Seq;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * /api/rail 的「一轮一行」索引纯函数（不依赖起服务）。[速览全量化 §2]
 *
 * <p>要守住的契约只有一条：索引里的两句话必须与前端 {@code js/rail.js} 从 DOM 上算出来的
 * 一模一样。否则速览同一条轮会出现"两个版本"（滚到那儿是一句、侧栏写着另一句），
 * 用户就会当成 bug 报上来。故断言全部照 DOM 判据写：
 * 提问 = 本轮首条非 observation USER 的首个非 synthetic text；
 * 回答 = 本轮最后一个"含文本的 assistant 气泡"的<b>首个</b> text part。
 */
class RailTurnsTest {

    private static Message user(long i, String text) {
        return Message.user("u" + i, text);
    }

    private static Message obs(long i, String out) {
        return Message.observation("o" + i, "call_" + i, out);
    }

    /** 一条 assistant，parts 按给定顺序塞进去（null 表示该位放一个工具调用）。 */
    private static Message asst(long i, Object... textsOrTool) {
        // 单个裸 null 实参会被当成"整个数组是 null"而不是"一个 null 元素"，这里补回语义
        if (textsOrTool == null) textsOrTool = new Object[]{null};
        List<Part> parts = new ArrayList<>();
        int t = 0;
        for (Object o : textsOrTool) {
            if (o == null) {
                parts.add(new Part.ToolCallPart("c" + i + "_" + (t++), "bash", "{}",
                        new Part.ToolState.Completed(1L, null, "ok")));
            } else if (o instanceof Boolean synthetic) {
                parts.add(new Part.Text("系统注入", synthetic));
            } else {
                parts.add(new Part.Text(String.valueOf(o), false));
            }
        }
        return new Message("a" + i, Message.Role.ASSISTANT, null, parts, null, null, false, 0L);
    }

    private static List<Seq> rows(Message... ms) {
        List<Seq> out = new ArrayList<>();
        for (int i = 0; i < ms.length; i++) out.add(new Seq(i + 1L, ms[i]));
        return out;
    }

    /** 变长版：消息条数在运行时才知道（下面「一条提问 + 几十条 observation」那条用例）。 */
    private static List<Seq> seqsOf(List<Message> ms) {
        List<Seq> out = new ArrayList<>();
        for (int i = 0; i < ms.size(); i++) out.add(new Seq(i + 1L, ms.get(i)));
        return out;
    }

    /* ---------------- 轮切分 ---------------- */

    @Test
    void 一轮压成一行含提问与最终回答() {
        List<ServeCommand.RailTurn> r = ServeCommand.railTurns(rows(
                user(1, "帮我把计数器改成线程安全"),
                asst(2, null),                 // 只有工具调用，不是回答
                obs(2, "done"),
                asst(3, "已改为 AtomicLong")), 100);
        assertEquals(1, r.size());
        assertEquals("帮我把计数器改成线程安全", r.get(0).q());
        assertEquals("已改为 AtomicLong", r.get(0).a());
        assertEquals(1, r.get(0).tools(), "工具计数用于体量提示");
        assertEquals(1L, r.get(0).seq());
        assertFalse(r.get(0).cont());
    }

    @Test
    void 多轮按文档顺序各自成行() {
        List<ServeCommand.RailTurn> r = ServeCommand.railTurns(rows(
                user(1, "问题一"), asst(2, "回答一"),
                user(3, "问题二"), asst(4, null), obs(4, "x"), asst(5, "回答二")), 100);
        assertEquals(2, r.size());
        assertEquals(List.of("问题一", "问题二"), List.of(r.get(0).q(), r.get(1).q()));
        assertEquals(List.of(1L, 3L), List.of(r.get(0).seq(), r.get(1).seq()));
    }

    @Test
    void 工具回传的USER不算提问() {
        // 线上真实形态：一条提问 + 几百条 observation。索引必须只出一行，且 q 是那句真提问
        List<Message> ms = new ArrayList<>();
        ms.add(user(1, "查一下工作目录怎么定"));
        for (int i = 2; i < 12; i++) {
            ms.add(obs(i, "工具输出 " + i));
            ms.add(asst(i, (Object) null));
        }
        List<ServeCommand.RailTurn> r = ServeCommand.railTurns(seqsOf(ms), 100);
        assertEquals(1, r.size(), "observation 绝不能被当成新一轮");
        assertEquals("查一下工作目录怎么定", r.get(0).q());
    }

    /* ---------------- 引擎注入伪轮（对齐前端 buildTurns 分组，本次修复的主契约） ---------------- */

    /** 一条引擎注入（doom-loop 提醒 / 压缩续跑提示）：role=USER 且无 toolCallId。 */
    private static Message inject(long i, String text, Part.Origin origin) {
        return Message.engineUser("e" + i, text, origin);
    }

    @Test
    void 引擎注入不占速览一行() {
        // 病症（实测 web-1797933187331 seq=412）：/api/rail 按 UI 轨 turnStart 切轮，把一条
        // 防死循环提醒切成独立索引行 → ① 侧栏把引擎机制列成"你：[harness-j 防死循环提醒]…"；
        // ② 点它时前端 DOM 里没有 data-seq=412 的 .wrap.turn（buildTurns 让注入就地留在上一轮），
        //    reveal() 一路空翻到库底，报"离当前画面太远，已翻了 24 页仍未到" —— 死条目。
        List<ServeCommand.RailTurn> r = ServeCommand.railTurns(rows(
                user(1, "真实提问"), asst(2, "第一段答"),
                inject(3, "[harness-j 防死循环提醒] 别再重试同一调用", Part.Origin.ENGINE),
                asst(4, "最终答案")), 100);
        assertEquals(1, r.size(), "注入不得另起一行");
        assertEquals(1L, r.get(0).seq(), "该轮轮首仍是那句真人提问");
        assertEquals("真实提问", r.get(0).q());
        assertFalse(r.stream().anyMatch(x -> x.q().contains("防死循环")), "侧栏不得出现引擎文案");
    }

    @Test
    void 子任务报告与压缩marker同样不算轮() {
        // SUBAGENT 与 marker(synthetic=true) 走的是同一判据 Message.isEngineAuthored；
        // 前端 isEngineInject 也已一并覆盖，两侧口径必须一致，否则又是"索引有、DOM 无"。
        Message marker = new Message("m1", Message.Role.USER, null,
                List.of(new Part.Text("What did we do so far?", true, Part.Origin.ENGINE)),
                null, null, false, 0L);
        List<ServeCommand.RailTurn> r = ServeCommand.railTurns(rows(
                user(1, "问"), asst(2, "答"),
                inject(3, "子智能体报告：explore 结论…", Part.Origin.SUBAGENT),
                marker, asst(6, "收尾回答")), 100);
        assertEquals(1, r.size());
        assertEquals("问", r.get(0).q());
        assertEquals("收尾回答", r.get(0).a(), "注入不切断该轮，最终答案仍取最后一条 assistant");
    }

    @Test
    void 整段只有注入时会话不产出空行() {
        // 极端形态：会话开头就是压缩 marker（重启续跑）。没有真人轮就没有可跳转的条目，
        // 回空列表即可 —— 造一条 q/a 皆空的行会让速览出现点不动的空条目。
        List<ServeCommand.RailTurn> r = ServeCommand.railTurns(
                rows(inject(1, "[harness-j 压缩续跑提示]", Part.Origin.ENGINE)), 100);
        assertTrue(r.isEmpty(), "注入既不算提问也不算轮首，不该凭空一行");
    }

    @Test
    void 索引判据与切页判据的口径差是有意保留的() {
        // 现在唯一保留的两轨差是：索引/计数（railTurns + countTurns + turnCount）走渲染轨，
        // 而切页游标（cutTurns 里的 Seq.turnStart）仍走 UI 轨 —— 后者换成更严判据会改变
        // 每页装多少内容，连带影响已验收的"首屏 < 300KB"（§7-1）。
        // 谁把 cutTurns 也一起改了，这条会红。
        dev.harnessj.schema.Seq inj = new Seq(2L, inject(2, "提醒", Part.Origin.ENGINE));
        assertTrue(inj.turnStart(), "UI 轨：注入仍算轮首（分页游标依赖它，勿动）");
        assertFalse(ServeCommand.isRailTurnStart(inj, inj.message()), "渲染轨：索引/计数不算轮");
        dev.harnessj.schema.Seq ask = new Seq(1L, user(1, "问"));
        assertTrue(ServeCommand.isRailTurnStart(ask, ask.message()));
    }

    @Test
    void 速览条目数必须等于turnCount的总轮数() {
        // 这是本次（2A）要钉死的不变式：同一会话页面上并列「共 N 轮」（= idx.turns.length）与
        // 「已加载 X / Y 轮」（Y = totalTurns = turnCount()）。修前两者是 17 与 18 —— 因为
        // turnCount 走 UI 轨而索引走渲染轨，差的那 1 就是注入伪轮。
        // 断言写在同一份数据上，谁把两个判据改回不同轨，这条立刻红。
        var store = new dev.harnessj.store.InMemorySessionStore();
        store.create("s1", "/tmp", "m");
        store.appendMessage("s1", user(1, "真提问一"));
        store.appendMessage("s1", asst(2, "答一"));
        store.appendMessage("s1", inject(3, "[harness-j 防死循环提醒] 别再重试", Part.Origin.ENGINE));
        store.appendMessage("s1", asst(4, "换个方法后答完"));
        store.appendMessage("s1", user(5, "真提问二"));
        store.appendMessage("s1", obs(5, "输出"));

        List<dev.harnessj.schema.Seq> win = store.pageMessages("s1", 0, 100);
        int indexed = ServeCommand.railTurns(win, WebDefaults.DEF_RAIL_LEAD_CHARS).size();
        assertEquals(store.turnCount("s1"), indexed, "总轮数与速览条目数必须同源");
        assertEquals(2, indexed, "两条真人提问；注入不占名额");
        assertEquals(2, ServeCommand.countTurns(win), "页内轮数（分子）也同轨，否则已加载会超过总共");
        assertEquals(3, win.stream().filter(dev.harnessj.schema.Seq::turnStart).count(),
                "UI 轨仍是 3 —— 切页判据没被顺手动过");
    }

    /* ---------------- 回答选取（对齐 DOM 判据） ---------------- */

    @Test
    void 一条assistant内多个文本段取最后一个() {
        // 落库形态：一条 assistant 可能塞了多个 text part。history.renderMessage 会给
        // 每个 part 各建一个 .msg.assistant>.bubble，而 rowsOf 反复覆盖取最后一个 →
        // 后端必须同样取最后一个，否则速览那句话与屏幕上看到的不是一句。
        List<ServeCommand.RailTurn> r = ServeCommand.railTurns(rows(
                user(1, "问"), asst(2, "第一段", "第二段")), 100);
        assertEquals("第二段", r.get(0).a());
    }

    @Test
    void 取最后一条assistant的回答() {
        List<ServeCommand.RailTurn> r = ServeCommand.railTurns(rows(
                user(1, "问"),
                asst(2, "我先看一下现有实现"),
                asst(3, null), obs(3, "输出"),
                asst(4, "最终答案")), 100);
        assertEquals("最终答案", r.get(0).a());
    }

    @Test
    void 系统注入文本不作答语() {
        List<ServeCommand.RailTurn> r = ServeCommand.railTurns(rows(
                user(1, "问"), asst(2, "真回答"), asst(3, Boolean.TRUE)), 100);
        assertEquals("真回答", r.get(0).a(), "synthetic（压缩续跑提示等）不是模型答的话");
    }

    @Test
    void 只有工具没有答案时a为空但行仍在() {
        List<ServeCommand.RailTurn> r = ServeCommand.railTurns(rows(
                user(1, "问"), asst(2, (Object) null), obs(2, "out")), 100);
        assertEquals(1, r.size());
        assertEquals("", r.get(0).a());
        assertEquals("问", r.get(0).q());
    }

    @Test
    void 页首残尾标cont并保留提问空位() {
        // 窗口从某轮中间开始（该轮 USER 在更早的页里）—— 前端据此标「⤒ 上文续」
        List<ServeCommand.RailTurn> r = ServeCommand.railTurns(rows(
                obs(9, "结果"), asst(10, "接着答"), user(11, "新问题"), asst(12, "答二")), 100);
        assertEquals(2, r.size());
        assertTrue(r.get(0).cont(), "首行没有对应的 USER，是上一页那轮的尾巴");
        assertEquals("", r.get(0).q());
        assertEquals("接着答", r.get(0).a());
        assertFalse(r.get(1).cont());
        assertEquals("新问题", r.get(1).q());
    }

    @Test
    void 老库无origin的压缩marker同样不算轮() {
        // origin 是后加的分量：老库里压缩 marker 只有 synthetic=true、origin 缺省。
        // Message.isEngineAuthored() 刻意不看 synthetic（它服务压缩轨），所以 isHumanTurn
        // 会把这种行判成真人轮；速览必须以渲染侧为准（前端 isEngineInject 认 synthetic），
        // 否则又是一条"索引有行、DOM 无宿主"的死条目。
        Message legacy = new Message("m0", Message.Role.USER, null,
                List.of(new Part.Text("What did we do so far?", true)), null, null, false, 0L);
        assertTrue(legacy.isHumanTurn(), "压缩轨口径：origin 缺省算非代笔（勿动，影响模型输入保护）");
        dev.harnessj.schema.Seq s = new Seq(1L, legacy);
        assertTrue(s.turnStart(), "UI 轨仍算轮首");
        assertFalse(ServeCommand.isRailTurnStart(s, legacy), "渲染轨：整段 synthetic 不是真人提问");
        // 掺了真人那一句就必须回到"算一轮"（every 语义，与前端同判据）
        Message mixed = new Message("m1", Message.Role.USER, null,
                List.of(new Part.Text("我补一句", false, Part.Origin.HUMAN),
                        new Part.Text("引擎尾注", true, Part.Origin.ENGINE)), null, null, false, 0L);
        assertTrue(ServeCommand.isRailTurnStart(new Seq(2L, mixed), mixed), "含真人文本段仍算一轮");
    }

    /* ---------------- 摘要截断 ---------------- */

    @Test
    void 折叠空白并截到上限带省略号() {
        String long800 = "字".repeat(800);
        assertEquals("字".repeat(50) + "…", ServeCommand.railLead(long800, 50));
        assertEquals("一行 二行 三行", ServeCommand.railLead("一行\n\n 二行\t 三行", 100));
        assertEquals("", ServeCommand.railLead("   \n  ", 100), "整段都是空白等于没有内容");
        assertEquals("", ServeCommand.railLead(null, 100));
    }

    @Test
    void 索引每句不超过后端约定长度() {
        String big = "很长的提问 ".repeat(500);
        List<ServeCommand.RailTurn> r = ServeCommand.railTurns(
                rows(user(1, big), asst(2, big)), WebDefaults.DEF_RAIL_LEAD_CHARS);
        int cap = WebDefaults.DEF_RAIL_LEAD_CHARS + 1;   // +1 给省略号
        assertTrue(r.get(0).q().length() <= cap, "q=" + r.get(0).q().length());
        assertTrue(r.get(0).a().length() <= cap, "a=" + r.get(0).a().length());
    }

    /* ---------------- 裁页：turns + 字节闸门 ---------------- */

    private static ServeCommand.RailTurn r(long seq, String q, String a) {
        return new ServeCommand.RailTurn(seq, false, q, a, 0);
    }

    @Test
    void 索引页取最近turns行并给出正确的下一游标() {
        List<ServeCommand.RailTurn> rows = List.of(r(1, "问1", "答1"), r(5, "问2", "答2"), r(9, "问3", "答3"));
        List<Seq> win = rows(  // 窗口首条 seq=1 → 已摸到库底
                user(1, "问1"), asst(2, "答1"), user(5, "问2"), asst(6, "答2"), user(9, "问3"), asst(10, "答3"));
        ServeCommand.RailPage p = ServeCommand.railPageOf(rows, win, 2);
        assertEquals(2, p.items().size());
        assertEquals(List.of(5L, 9L), p.items().stream().map(ServeCommand.RailTurn::seq).toList());
        assertEquals(5L, p.oldest(), "下一页 before=本页最小轮首 seq");
        assertEquals(9L, p.newest());
        // 第 1 轮（seq=1）没发出去 → 即使已摸到库底也必须报 hasMore，否则那一轮永远进不了速览
        assertTrue(p.hasMore());
        // 页大小够装下全部：此时页首就是第 1 轮且已到库底 → 收工，不能再报 hasMore
        ServeCommand.RailPage full = ServeCommand.railPageOf(rows, win, 5);
        assertEquals(3, full.items().size());
        assertEquals(1L, full.oldest());
        assertFalse(full.hasMore(), "已到库底且一轮不丢，再翻就是白请求");
        ServeCommand.RailPage p2 = ServeCommand.railPageOf(rows, rows(  // 窗口从 seq=4 起 → 库底未到
                user(4, "x")), 2);
        assertTrue(p2.hasMore(), "窗口没到 1，说明库里还有更早的轮次");
    }

    @Test
    void 索引页至少留一行且游标绝不回零() {
        // 只有一行的会话（线上真实形态：一条提问 + 几百条工具往返）
        ServeCommand.RailPage p = ServeCommand.railPageOf(List.of(r(1, "问", "答")),
                List.of(new Seq(1L, user(1, "问"))), 100);
        assertEquals(1, p.items().size());
        assertEquals(1L, p.oldest(), "oldest=0 会让前端 before=0 变成\"从最新再取一遍\"的死循环");
        assertFalse(p.hasMore());
    }

    @Test
    void 字节闸门先切轮数再裁字节() {
        // 每行 ~600 字符，闸门 2KB：只能留下尾部几条。闸门算在 turns 切完的页上，
        // 若先按整表算预算，被 turns 排除的老行会把该发的一起裁没。
        List<ServeCommand.RailTurn> rows = new ArrayList<>();
        for (int i = 1; i <= 40; i++) rows.add(r(i * 10L, "提".repeat(300), "答".repeat(300)));
        List<Seq> win = List.of(new Seq(400L, user(400, "x")));   // 未到库底
        ServeCommand.RailPage p = ServeCommand.railPageOf(rows, win, 8);
        assertTrue(p.items().size() <= 8, "轮数闸生效");
        assertTrue(utf8(p) <= WebDefaults.DEF_RAIL_MAX_PAGE_BYTES, "字节闸生效: " + utf8(p));
        assertTrue(p.hasMore(), "裁掉的是更老的部分，不是不存在");
        assertEquals(p.items().get(0).seq(), p.oldest(), "游标必须指向实际发出的第一行");
    }

    private static int utf8(ServeCommand.RailPage p) {
        int n = 0;
        for (ServeCommand.RailTurn t : p.items()) n += ServeCommand.railTurnJson(t).getBytes(java.nio.charset.StandardCharsets.UTF_8).length + 1;
        return n;
    }

    @Test
    void 索引行JSON保留引号与换行不破坏结构() {
        // 提问里常有英文引号（本轮用户那句就带了反引号）——裸拼会把接口打红
        String j = ServeCommand.railTurnJson(r(3L, "他说 \"先跑测试\"\n再来一轮", "ok"));
        assertTrue(j.startsWith("{\"seq\":3,\"q\":\""), j);
        assertTrue(j.contains("\\\""), "双引号必须转义: " + j);
        assertFalse(j.contains("\n"), "换行不能裸着进 JSON: " + j);
    }

    @Test
    void 空输入返回空列表() {
        assertTrue(ServeCommand.railTurns(List.of(), 100).isEmpty());
        assertTrue(ServeCommand.railTurns(null, 100).isEmpty());
        ServeCommand.RailPage p = ServeCommand.railPageOf(List.of(), List.of(), 8);
        assertEquals(0L, p.oldest());
        assertFalse(p.hasMore(), "空会话不该让前端继续翻");
    }

    /* ---------------- 参数钳制 ---------------- */

    @Test
    void turns非法回默认越界钳上限() {
        assertEquals(WebDefaults.DEF_RAIL_TURNS, ServeCommand.clampRailTurns(null));
        assertEquals(WebDefaults.DEF_RAIL_TURNS, ServeCommand.clampRailTurns(""));
        assertEquals(WebDefaults.DEF_RAIL_TURNS, ServeCommand.clampRailTurns("abc"));
        assertEquals(WebDefaults.DEF_RAIL_TURNS, ServeCommand.clampRailTurns("0"));
        assertEquals(WebDefaults.DEF_RAIL_TURNS, ServeCommand.clampRailTurns("-3"));
        assertEquals(WebDefaults.DEF_RAIL_TURNS_MAX, ServeCommand.clampRailTurns("99999"));
        assertEquals(30, ServeCommand.clampRailTurns(" 30 "));
    }
}
