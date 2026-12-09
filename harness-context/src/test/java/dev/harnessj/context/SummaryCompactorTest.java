package dev.harnessj.context;

import dev.harnessj.schema.Message;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 切 tail 的边界对齐：protect_last_n 兜底后切点必须落在 user 轮起点，绝不在 tool_call↔observation 之间。
 */
class SummaryCompactorTest {

    private static Message user(String id) {
        return Message.user(id, "q-" + id);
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
}
