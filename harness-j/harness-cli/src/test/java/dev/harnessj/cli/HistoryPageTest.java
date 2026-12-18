package dev.harnessj.cli;

import dev.harnessj.common.WebDefaults;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.Seq;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * /api/history 的裁页与参数解析纯函数（不依赖起服务）。[历史分页方案 §3.5 / §5 步骤 3]
 *
 * <p>这些是整条分页链路最容易静默出错的地方：轮边界算错 → 提问和它的执行过程被切在两页；
 * hasMore 算错 → 前端 IntersectionObserver 要么死循环请求（页面直接卡死，正是本次要修的病），
 * 要么提前收工翻不到头。全部写成断言而不是"上线看一眼"。
 */
class HistoryPageTest {

    /** 造一条消息。observation 必须建成 USER + toolCallId —— 那才是落库的真形态。 */
    private static Message user(long i) {
        return Message.user("u" + i, "问题" + i);
    }

    private static Message asst(long i) {
        return Message.assistant("a" + i);
    }

    private static Message obs(long i) {
        return Message.observation("o" + i, "call_" + i, "结果");
    }

    /** 按给定的角色序列造升序游标列表，seq 从 1 起（StoreDefaults.DEF_SEQ_START）。 */
    private static List<Seq> rows(Message... ms) {
        List<Seq> out = new ArrayList<>();
        for (int i = 0; i < ms.length; i++) out.add(new Seq(i + 1L, ms[i]));
        return out;
    }

    private static List<Long> seqs(List<Seq> rows) {
        return rows.stream().map(Seq::value).toList();
    }

    /* ---------------- cutTurns：轮边界 ---------------- */

    @Test
    void 一轮包含提问与其全部执行过程() {
        // U A O A | U A O A O A —— 两轮，第二轮里夹 observation
        List<Seq> all = rows(user(1), asst(1), obs(1), asst(2), user(3), asst(3), obs(3), asst(4));
        assertEquals(seqs(all), seqs(ServeCommand.cutTurns(all, 2)), "页大小够就把整个窗口交出");
        assertEquals(List.of(5L, 6L, 7L, 8L), seqs(ServeCommand.cutTurns(all, 1)),
                "取 1 轮 = 从该轮的 USER 起，绝不能只给最后一条");
    }

    @Test
    void 轮数不足时整窗返回并容忍上文续() {
        // 首页尾部是"上一轮未取完的尾巴"（首条是 ASSISTANT）：不得抛错、不得丢卡
        List<Seq> tail = rows(asst(1), obs(2), asst(3), user(4), asst(4));
        List<Seq> got = ServeCommand.cutTurns(tail, 8);
        assertEquals(seqs(tail), seqs(got), "不足 turns 轮时整窗返回");
        assertFalse(got.get(0).turnStart(), "页首允许是 ASSISTANT，前端标「⤒ 上文续」");
        assertEquals(1, ServeCommand.countTurns(got), "轮数按 USER 计，尾巴不算一轮");
    }

    @Test
    void observation与system都不算轮边界() {
        // 一次任务里工具返回可能有几十条：把 observation 当轮起点 → turns 彻底失真
        List<Seq> all = rows(user(1), obs(1), obs(2), obs(3), obs(4), asst(5));
        assertEquals(1, ServeCommand.countTurns(ServeCommand.cutTurns(all, 1)));
        List<Seq> mixed = rows(Message.system("sy", "s"), user(1), obs(1), Message.system("sy2", "s"), user(2));
        assertEquals(2, ServeCommand.countTurns(mixed));
        assertEquals(List.of(1L, 2L, 3L, 4L, 5L), seqs(ServeCommand.cutTurns(mixed, 5)));
    }

    @Test
    void 切点落在USER时不劈开同一轮() {
        // 3 轮 × 每轮 2 条；turns=2 → 必须从第 2 条的 USER 起（seq 3）
        List<Seq> all = rows(user(1), asst(1), user(2), asst(2), user(3), asst(3));
        assertEquals(List.of(3L, 4L, 5L, 6L), seqs(ServeCommand.cutTurns(all, 2)));
        assertEquals(List.of(5L, 6L), seqs(ServeCommand.cutTurns(all, 1)));
        assertTrue(ServeCommand.cutTurns(all, 2).get(0).turnStart(), "切点必须正好是 USER");
    }

    @Test
    void 空输入与非正turns返回空列表() {
        assertTrue(ServeCommand.cutTurns(List.of(), 8).isEmpty());
        assertTrue(ServeCommand.cutTurns(null, 8).isEmpty());
        assertTrue(ServeCommand.cutTurns(rows(user(1), asst(2)), 0).isEmpty(), "turns=0 不抛，交调用方 clamp");
        assertTrue(ServeCommand.cutTurns(rows(user(1), asst(2)), -3).isEmpty());
        assertEquals(0, ServeCommand.countTurns(List.of()));
        assertEquals(0, ServeCommand.countTurns(null));
    }

    /* ---------------- pageOf：hasMore / 游标 ---------------- */

    @Test
    void 裁掉的窗口头部留给下一页且不重叠() {
        List<Seq> win = rows(user(1), asst(1), user(2), asst(2), user(3), asst(3));
        ServeCommand.HistoryPage p = ServeCommand.pageOf(win, 2);
        assertEquals(List.of(3L, 4L, 5L, 6L), seqs(p.items()));
        assertEquals(2, p.turns());
        assertEquals(3, p.oldest(), "下一页的 before 游标 = 本页最小 seq");
        assertEquals(6, p.newest());
        assertTrue(p.hasMore(), "seq 1-2 被裁掉了，必须还能往上翻");

        // 下一页：窗口 = before=3 往前读 → 严格小于 3，与本页无交集（重叠会让前端重复插卡）
        List<Seq> prev = new ArrayList<>();
        for (Seq s : win) if (s.value() < p.oldest()) prev.add(s);
        ServeCommand.HistoryPage p2 = ServeCommand.pageOf(prev, 2);
        assertEquals(List.of(1L, 2L), seqs(p2.items()));
        assertFalse(p2.hasMore(), "游标已经摸到 seq=1 → 库底，不得再报 hasMore（否则 IO 空转）");
    }

    @Test
    void 窗口读满时仍报hasMore除非已到库底() {
        // 一轮里挤了 DEF_HISTORY_MAX_MSGS 条消息（真实场景：超长任务 + 大量工具调用）
        List<Seq> full = new ArrayList<>();
        full.add(new Seq(1, user(1)));
        for (int i = 2; i <= WebDefaults.DEF_HISTORY_MAX_MSGS; i++) full.add(new Seq(i, asst(i)));
        ServeCommand.HistoryPage atFloor = ServeCommand.pageOf(full, 8);
        assertEquals(full.size(), atFloor.items().size(), "不足 turns 轮 → 整窗返回（含上文续尾巴）");
        assertFalse(atFloor.hasMore(), "窗口首条已是 seq=1：库里没有更早的了");

        // 同样读满，但窗口起点不在 seq 1 → 前面还有内容
        List<Seq> mid = new ArrayList<>();
        for (int i = 100; i < 100 + WebDefaults.DEF_HISTORY_MAX_MSGS; i++) {
            mid.add(new Seq(i, i == 100 ? user(i) : asst(i)));
        }
        ServeCommand.HistoryPage p = ServeCommand.pageOf(mid, 1);
        assertTrue(p.hasMore(), "窗口被 MAX_MSGS 截短且未到库底 → 必须继续给翻页入口");
    }

    @Test
    void 空窗口不炸且游标为零() {
        ServeCommand.HistoryPage p = ServeCommand.pageOf(List.of(), 8);
        assertTrue(p.items().isEmpty());
        assertEquals(0, p.oldest());
        assertEquals(0, p.newest());
        assertEquals(0, p.turns());
        assertFalse(p.hasMore(), "空会话 hasMore=false，前端据此显示「已加载全部」而不是继续请求");
        assertFalse(ServeCommand.pageOf(null, 8).hasMore());
    }

    /* ---------------- trimToBytes：页体积闸门 ---------------- */

    @Test
    void 单轮巨无霸会话按字节裁页且保住最新消息() {
        // 线上实测：一条提问 + 163 条工具往返（整会话只有 1 轮），按轮裁页切不开，
        // 8 轮那一页 464KB —— 超过 §7-1 的"首屏响应体 < 300KB"。字节闸门是最后一道。
        List<String> big = new ArrayList<>();
        for (int i = 0; i < 120; i++) big.add("x".repeat(4000));   // ≈ 480KB
        assertEquals(0, ServeCommand.trimToBytes(big, 1024 * 1024), "未超闸门一个字节都不裁");
        int from = ServeCommand.trimToBytes(big, 100_000);
        assertTrue(from > 0, "超闸门必须从页首裁掉，实得 from=" + from);
        long left = 0;
        for (int i = from; i < big.size(); i++) left += big.get(i).length() + 1;
        assertTrue(left <= 100_000, "裁后总长回到闸门内，实得 " + left);
        assertEquals(120 - from, big.size() - from);
        // 关键：最新的（尾部）必须保住 —— 裁到空会让首屏什么都不显示
        assertTrue(from < big.size(), "至少保留一条（最新消息不得被裁掉）");
        assertEquals("x".repeat(4000), big.get(big.size() - 1));
    }

    @Test
    void 单条就超闸门时不裁到零() {
        List<String> one = new ArrayList<>(List.of("y".repeat(900_000)));
        assertEquals(0, ServeCommand.trimToBytes(one, 1000), "唯一一条必须留下，否则首屏空白");
        List<String> two = new ArrayList<>(List.of("y".repeat(900_000), "z".repeat(10)));
        assertEquals(1, ServeCommand.trimToBytes(two, 1000), "先裁页首，保住最后那条");
        assertTrue(ServeCommand.trimToBytes(List.of(), 1000) == 0);
        assertEquals(0, ServeCommand.trimToBytes(null, 1000));
    }

    @Test
    void 裁页后游标与轮数按实际发出内容回写() {
        // oldest 必须是"发出去的第一条"的 seq：若仍报裁之前的值，前端下一页 before 会跳过
        // 被裁那段（seq 不满足 < oldest），那些消息永远取不回来。
        List<Seq> win = rows(user(1), asst(1), user(2), asst(2), user(3), asst(3));
        ServeCommand.HistoryPage p = ServeCommand.pageOf(win, 3);
        assertEquals(1, p.oldest());
        List<String> jsons = new ArrayList<>();
        for (Seq s : p.items()) jsons.add("{\"seq\":" + s.value() + ",\"t\":\"" + "x".repeat(300) + "\"}");
        int from = ServeCommand.trimToBytes(jsons, 700);
        assertTrue(from > 0, "预算 700 时应裁掉页首，实得 from=" + from);
        List<Seq> kept = p.items().subList(from, p.items().size());
        long newOldest = kept.get(0).value();
        assertTrue(newOldest > p.oldest(), "裁后 oldest 上移：" + p.oldest() + " → " + newOldest);
        assertEquals(p.newest(), kept.get(kept.size() - 1).value(), "最新那条绝不能被裁掉（首屏少一段回答）");
        // 被裁掉的 seq 严格落在 [旧oldest, 新oldest) → 下一页 before=新oldest 必然取回，不丢
        for (int i = 0; i < from; i++) {
            long dropped = p.items().get(i).value();
            assertTrue(dropped >= p.oldest() && dropped < newOldest,
                    "被裁 seq=" + dropped + " 应能被 before=" + newOldest + " 的下一页取回");
        }
    }

    /* ---------------- 参数解析 ---------------- */

    @Test
    void turns参数clamp且非法回默认() {
        assertEquals(WebDefaults.DEF_HISTORY_TURNS, ServeCommand.clampTurns(null));
        assertEquals(WebDefaults.DEF_HISTORY_TURNS, ServeCommand.clampTurns(""));
        assertEquals(WebDefaults.DEF_HISTORY_TURNS, ServeCommand.clampTurns("abc"), "非数字回默认而不是抛 500");
        assertEquals(1, ServeCommand.clampTurns("1"));
        assertEquals(WebDefaults.DEF_HISTORY_TURNS, ServeCommand.clampTurns("0"), "0 视为未指定");
        assertEquals(WebDefaults.DEF_HISTORY_TURNS, ServeCommand.clampTurns("-5"));
        assertEquals(WebDefaults.DEF_HISTORY_TURNS_MAX, ServeCommand.clampTurns("99999"),
                "上限必须挡住：turns=99999 等于让页面一次把全表扫回来，正是本次要修的病");
        assertEquals(20, ServeCommand.clampTurns(" 20 "));
    }

    @Test
    void 游标非法一律当零从最新取() {
        assertEquals(0, ServeCommand.clampCursor(null));
        assertEquals(0, ServeCommand.clampCursor(""));
        assertEquals(0, ServeCommand.clampCursor("oldest"), "非数字游标不得被当成 1 而跳过最新消息");
        assertEquals(0, ServeCommand.clampCursor("-7"), "负游标按 0（= 从最新一条开始）");
        assertEquals(210, ServeCommand.clampCursor("210"));
        assertEquals(Long.MAX_VALUE, ServeCommand.clampCursor(String.valueOf(Long.MAX_VALUE)));
    }

    /* ---------------- 一路翻到底：全库覆盖 ---------------- */

    @Test
    void 连续翻页合起来恰好是全量且不重复() {
        // 50 轮 × (U + 2A + 1 observation) = 200 条，turns=7 一路翻到底。
        // 这条是"分页不丢消息"的总保证 —— 丢一条就是页面上少一张工具卡。
        List<Seq> all = new ArrayList<>();
        long seq = 0;
        int turns = 50;
        for (int t = 1; t <= turns; t++) {
            all.add(new Seq(++seq, user(t)));
            all.add(new Seq(++seq, asst(t)));
            all.add(new Seq(++seq, obs(t)));
            all.add(new Seq(++seq, asst(t + 100)));
        }
        java.util.Set<Long> seen = new java.util.LinkedHashSet<>();
        long before = 0;
        int pages = 0, accTurns = 0;
        while (pages++ < 100) {
            // 模拟 store：取 before 之前最近 MAX_MSGS 条，升序
            List<Seq> win = new ArrayList<>();
            for (Seq s : all) if (before <= 0 || s.value() < before) win.add(s);
            int from = Math.max(0, win.size() - WebDefaults.DEF_HISTORY_MAX_MSGS);
            win = win.subList(from, win.size());
            ServeCommand.HistoryPage p = ServeCommand.pageOf(win, 7);
            if (p.items().isEmpty()) break;
            for (Seq s : p.items()) assertTrue(seen.add(s.value()), "重复命中 seq=" + s.value() + " → 前端会插重复卡片");
            accTurns += p.turns();
            before = p.oldest();
            if (!p.hasMore()) break;
        }
        assertEquals(all.size(), seen.size(), "翻到底必须覆盖全部消息，实际页数=" + pages);
        assertEquals(turns, accTurns, "每轮恰好被计入一次（跨页不重计、不遗漏）");
        assertEquals(1, before, "最后一轮应从 seq=1 开始");
    }
}
