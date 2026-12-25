package dev.harnessj.context;

import dev.harnessj.schema.Message;
import dev.harnessj.schema.Part;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 切 tail：按「轮」保护，保护区 = max(token预算, min(N轮, ceiling))，且绝不拆 tool_call↔observation 对、绝不尾部清零。
 */
class SummaryCompactorTest {

    private static Message user(String id) {
        return Message.user(id, "q-" + id);
    }

    private static Message userN(String id, int len) {
        return Message.user(id, "x".repeat(len));
    }

    private static Message obs(String id, String callId) {
        return Message.observation(id, callId, "o");
    }

    @Test
    void 已是user轮起点不动() {
        List<Message> all = List.of(user("0"), Message.assistant("1"), user("2"), Message.assistant("3"));
        assertEquals(2, SummaryCompactor.Llm.alignBoundary(all, 2));
    }

    @Test
    void 落在observation上回退到本轮user() {
        // [user0, assistant(toolCall), obs1] —— 切点若落在 obs(2) 会拆对，须回退到 user(0) 之后… 实际最近 user 起点是 0。
        List<Message> all = List.of(user("0"), Message.assistant("1"), obs("2", "c1"));
        // idx=2 是 observation → 回退到 idx=1（assistant，非 user 起点）→ 再退到 idx=0（user 起点）。
        assertEquals(0, SummaryCompactor.Llm.alignBoundary(all, 2));
    }

    @Test
    void 落在assistant上回退到其所属轮() {
        List<Message> all = List.of(user("0"), user("1"), Message.assistant("2"), obs("3", "c1"), user("4"));
        // idx=3 observation → 退到 idx=2 assistant → 退到 idx=1 user（最近轮起点）。
        assertEquals(1, SummaryCompactor.Llm.alignBoundary(all, 3));
        // idx=0 边界（头）原样返回。
        assertEquals(0, SummaryCompactor.Llm.alignBoundary(all, 0));
    }

    @Test
    void 切点到size或越界保持全尾不压() {
        List<Message> all = List.of(user("0"), user("1"));
        assertEquals(2, SummaryCompactor.Llm.alignBoundary(all, 2));
        assertEquals(2, SummaryCompactor.Llm.alignBoundary(all, 99));
        assertEquals(0, SummaryCompactor.Llm.alignBoundary(all, -3));
    }

    // ---- resolveTailStart：按轮夹逼 ----

    @Test
    void 单条巨型消息不再尾部清零() {
        // 一轮，text=5000 字符、ratio=1 → 5000 token；budget=100 远小于，floor=2 → 仍保住这最后一轮（tailStart=0）。
        List<Message> all = List.of(userN("0", 5000));
        assertEquals(0, SummaryCompactor.Llm.resolveTailStart(all, 1.0, 100, 16_000, 2));
    }

    @Test
    void 纯token预算保留能装下的整轮() {
        // 三轮各 100 token（userN + assistant），budget=250 → 保 2 轮（tailStart=2）。floor 关闭。
        List<Message> all = List.of(
                userN("0", 100), Message.assistant("1"),
                userN("2", 100), Message.assistant("3"),
                userN("4", 100), Message.assistant("5"));
        assertEquals(2, SummaryCompactor.Llm.resolveTailStart(all, 1.0, 250, 16_000, 0));
    }

    @Test
    void floor把保护区扩到N轮() {
        // 三轮各 10 token，budget 极小（只够 1 轮），但 floor=3 → 扩到最早一轮（tailStart=0）。
        List<Message> all = List.of(userN("0", 10), userN("1", 10), userN("2", 10));
        assertEquals(0, SummaryCompactor.Llm.resolveTailStart(all, 1.0, 12, 16_000, 3));
        // floor=2 → 仅扩到中间轮起点（tailStart=1）。
        assertEquals(1, SummaryCompactor.Llm.resolveTailStart(all, 1.0, 12, 16_000, 2));
    }

    @Test
    void ceiling阻止floor把N个巨型轮撑爆() {
        // 三轮各 10000 token，floor=3 但 ceiling=15000 → 最多保 1 轮（缩到 tailStart=4），保护区 ≤ ceiling。
        List<Message> all = List.of(
                userN("0", 10_000), Message.assistant("1"),
                userN("2", 10_000), Message.assistant("3"),
                userN("4", 10_000), Message.assistant("5"));
        assertEquals(4, SummaryCompactor.Llm.resolveTailStart(all, 1.0, 100, 15_000, 3));
    }

    @Test
    void 切点始终落在user轮起点不拆对() {
        // [u0, a(toolCall), obs] 一整轮 + 第二轮起于 3。floor=1 → 保最新轮（tailStart=3）。
        List<Message> all = List.of(
                userN("0", 10), Message.assistant("1"), obs("2", "c1"),
                userN("3", 10), Message.assistant("4"));
        int s = SummaryCompactor.Llm.resolveTailStart(all, 1.0, 5, 16_000, 1);
        assertEquals(3, s);
        Message cut = all.get(s);
        assertTrue(cut.role() == Message.Role.USER && !cut.isObservation(), "切点必须是 user 轮起点");
    }

    @Test
    void 无user轮全入head() {
        // 微型历史（budget 容得下整段）：维持"全入 head"原语义。这类历史本就触不了线，
        // 切 tail 没有意义；同时它是 无user轮大历史必须切tail 的对照侧（防修复过头）。
        List<Message> all = List.of(Message.assistant("0"), obs("1", "c1"));
        assertEquals(2, SummaryCompactor.Llm.resolveTailStart(all, 1.0, 100, 16_000, 2));
    }

    @Test
    void 无user轮大历史必须切tail() {
        // 子智能体形状（只有 engineUser，isHumanTurn 恒假）+ 历史大到必然触线。
        // 旧实现：turnStarts 为空 → alignBoundary(n) 返回 n → tailStartId=null →
        // 投影 tail 全空，实测压完只剩 3 条 57 字（占 usable 0.01%，即"压缩后掉到约 1%"）。
        List<Message> l = new java.util.ArrayList<>();
        l.add(Message.engineUser("e0", "探查日志目录"));
        for (int i = 0; i < 40; i++) {
            l.add(Message.assistant("a" + i));
            l.add(Message.observation("o" + i, "c" + i, "z".repeat(4000)));
        }
        List<Message> all = List.copyOf(l);

        int s = SummaryCompactor.Llm.resolveTailStart(all, 1.0, 8_000, 20_000, 2);
        assertTrue(s < all.size(),
                "tail 不得为空（旧实现在此返回 size → tailStartId=null → 投影只剩 marker+summary）：s="
                        + s + " size=" + all.size());
        assertTrue(s > 0, "head 必须非空，否则压缩零收益：s=" + s);
        assertTrue(!all.get(s).isObservation(), "切点落在 observation 上会拆对：s=" + s);
    }

    // ---- 单轮超 ceiling：旧实现失效导致压缩零收益 → 预检恒触线 → 自挤死循环（CTX-09）----

    /** 一个真人轮 + N 个巨型 step（工具密集会话的形状）。 */
    private static List<Message> oneTurn(int steps, int obsLen) {
        List<Message> l = new java.util.ArrayList<>();
        l.add(userN("u0", 10));
        for (int i = 0; i < steps; i++) {
            l.add(Message.assistant("a" + i));
            l.add(obs("o" + i, "c" + i));
        }
        for (int i = 0; i < l.size(); i++) {
            if (l.get(i).isObservation()) {
                l.set(i, Message.observation("o" + i, "c" + i, "y".repeat(obsLen)));
            }
        }
        return List.copyOf(l);
    }

    /** tail 区间 [start, size) 的 token 量（与实现同源：ratio=1 → 1 字符≈1 token 量级）。 */
    private static int tailTokens(List<Message> all, int start) {
        int t = 0;
        for (int i = start; i < all.size(); i++) {
            t += dev.harnessj.context.TokenRatioEstimator.tokensOf(
                    dev.harnessj.context.PromptSizer.messageChars(all.get(i)), 1.0);
        }
        return t;
    }

    @Test
    void 单轮超ceiling时保护区必须回缩到ceiling内() {
        // 1 个真人轮装着 60 步×2000 字符 ≈ 120k token，远超 ceiling=15000。
        // 修复前：ceiling 回缩的唯一出口是「缩到最后一个真人轮为止」，而 byTurns==lastTurn
        // 使 while 条件恒假 → ceiling 完全不生效，实测保护区达 ceiling 的 6 倍 → 压缩零收益。
        List<Message> all = oneTurn(60, 2_000);
        int ceiling = 15_000;
        int s = SummaryCompactor.Llm.resolveTailStart(all, 1.0, 8_000, ceiling, 2);
        int kept = tailTokens(all, s);
        assertTrue(s > 0, "必须真的裁掉了 head（tailStart=" + s + "），否则压缩零收益");
        assertTrue(kept <= ceiling * 1.5,
                "保护区必须落在 ceiling 量级内，实际 kept=" + kept + " ceiling=" + ceiling);
        // 且必须留下非空 tail（旧的另一头：tail 清零 → 投影只剩 marker+summary）。
        assertTrue(s < all.size(), "tail 不得为空");
    }

    @Test
    void 单轮超ceiling时切点不得落在observation上() {
        // 切点若在 observation 上，会把 tool_call↔observation 拆到 head/tail 两侧。
        List<Message> all = oneTurn(40, 3_000);
        int s = SummaryCompactor.Llm.resolveTailStart(all, 1.0, 8_000, 12_000, 2);
        assertTrue(!all.get(s).isObservation(), "切点落在 observation 上会拆对：s=" + s);
    }

    @Test
    void 单轮未超ceiling时维持整轮保护不受影响() {
        // 回归护栏：正常形状（一轮 3 步、量级远小于 ceiling）仍走轮粒度，不得被 shrinkTail 接管。
        List<Message> all = List.of(
                userN("0", 10), Message.assistant("1"), obs("2", "c1"),
                userN("3", 10), Message.assistant("4"), obs("5", "c2"));
        assertEquals(3, SummaryCompactor.Llm.resolveTailStart(all, 1.0, 5, 16_000, 1),
                "单轮未超 ceiling 时仍按轮粒度切（floor=1 → 保最新轮起点）");
    }

    @Test
    void 并行工具批次整批进tail但不越轮起点() {
        // 一条 assistant 带 N 个 tool_call → N 条<b>连续</b> observation。切点不得落在 observation 上，
        // 否则该条会与其 tool_call 分处 tail/head 两侧（孤儿 observation）。整批只能一块进 tail。
        List<Message> l = new java.util.ArrayList<>();
        l.add(userN("u0", 10));
        List<Part> ps = new java.util.ArrayList<>();
        ps.add(new Part.Text("并行批次", false));
        for (int i = 0; i < 6; i++)
            ps.add(new Part.ToolCallPart("c" + i, "bash", "{\"c\":\"ls\"}",
                    new Part.ToolState.Completed(0L, null, "ok")));
        l.add(new Message("a0", Message.Role.ASSISTANT, null, ps, null,
                Message.FINISH_TOOL_CALLS, false, System.currentTimeMillis()));
        for (int i = 0; i < 6; i++)
            l.add(Message.observation("o" + i, "c" + i, "y".repeat(6000)));
        List<Message> all = List.copyOf(l);

        int s = SummaryCompactor.Llm.resolveTailStart(all, 1.0, 8_000, 12_000, 2);
        assertTrue(s > 0, "必须裁掉 head（至少把轮起点那条 user 划进 head），否则压缩零收益：s=" + s);
        assertTrue(!all.get(s).isObservation(), "切点落在 observation 上会拆对：s=" + s);
        assertEquals(Message.Role.USER, all.get(0).role(), "切点左侧首条应是真人轮起点");
        // 保护区必然容纳整个并行批次（不可拆），故其 token 量可以远超 budget —— 这是设计上的
        // 下界「一个完整 step」，由 stream_finish/pre_check 的止损闸兜住后续，不再空转。
        assertTrue(s >= 1 && s <= all.size() - 1, "tail 非空且 head 非空");
    }

    // ---- resolveTailBudgets：按 usable 比例自适应 + 绝对值覆盖 + 不变式 ----

    @Test
    void tail按usable比例推导() {
        // 1M 窗口 usable=960000：budget=×0.1=96000，ceiling=×0.2=192000。
        int[] bc = SummaryCompactor.Llm.resolveTailBudgets(960_000, 0.10, 0.20, 0, 0);
        assertEquals(96_000, bc[0]);
        assertEquals(192_000, bc[1]);
        // 128k 窗口 usable=108000：budget=10800，ceiling=21600。
        int[] b2 = SummaryCompactor.Llm.resolveTailBudgets(108_000, 0.10, 0.20, 0, 0);
        assertEquals(10_800, b2[0]);
        assertEquals(21_600, b2[1]);
    }

    @Test
    void 绝对值覆盖比例() {
        int[] bc = SummaryCompactor.Llm.resolveTailBudgets(960_000, 0.10, 0.20, 30_000, 200_000);
        assertEquals(30_000, bc[0]);
        assertEquals(200_000, bc[1]);
    }

    @Test
    void 不变式budget小于等于ceiling小于等于usable() {
        // 比例乱填（budget 比 ceiling 还大）也要被夹回 tailBudget≤ceiling≤usable。
        int[] bc = SummaryCompactor.Llm.resolveTailBudgets(1000, 0.9, 0.1, 0, 0);
        assertTrue(bc[0] <= bc[1] && bc[1] <= 1000 && bc[0] >= 1,
                "budget=" + bc[0] + " ceiling=" + bc[1]);
        // 极小 usable：仍 ≥1 且 budget=ceiling=usable。
        int[] tiny = SummaryCompactor.Llm.resolveTailBudgets(1, 0.10, 0.20, 0, 0);
        assertEquals(1, tiny[0]);
        assertEquals(1, tiny[1]);
    }
}
