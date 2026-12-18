package dev.harnessj.context;

import dev.harnessj.schema.Message;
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
        List<Message> all = List.of(Message.assistant("0"), obs("1", "c1"));
        assertEquals(2, SummaryCompactor.Llm.resolveTailStart(all, 1.0, 100, 16_000, 2));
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
