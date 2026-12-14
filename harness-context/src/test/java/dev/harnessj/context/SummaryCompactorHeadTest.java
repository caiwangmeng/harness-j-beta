package dev.harnessj.context;

import dev.harnessj.ctx.Ctx;
import dev.harnessj.llm.HistoryFlattener;
import dev.harnessj.llm.LlmClient;
import dev.harnessj.llm.LlmException;
import dev.harnessj.schema.Ids;
import dev.harnessj.schema.LlmEvent;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.ModelLimit;
import dev.harnessj.schema.Part;
import dev.harnessj.store.InMemorySessionStore;
import dev.harnessj.store.SessionStore;
import dev.harnessj.store.Task;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 摘要 head 质量：① 纳入工具调用 arguments（动作/文件路径记录）；② 作用于规范化视图——
 * 已 prune 的 observation 按占位符入 head，不消费模型看不到的全文；③ 超长 head 头尾双保留（首部 Goal 不丢）。
 */
class SummaryCompactorHeadTest {

    /** 捕获摘要请求 user prompt 的假 LLM。 */
    private static final class Capture implements LlmClient {
        final AtomicReference<String> prompt = new AtomicReference<>();

        @Override
        public void stream(Ctx ctx, Request req, LlmEventHandler handler) throws LlmException {
            prompt.set(req.messages().get(1).text());
            handler.onEvent(new LlmEvent.TextDelta("SUMMARY"));
            handler.onEvent(new LlmEvent.Finish(Message.FINISH_STOP, new Message.Usage(10, 5, 0, 0, 0)));
        }
    }

    private static Message toolCall(String id, String callId, String name, String args, String out, Long compactedAt) {
        Part.ToolCallPart tc = new Part.ToolCallPart(callId, name, args,
                new Part.ToolState.Completed(1L, compactedAt, out));
        return new Message(id, Message.Role.ASSISTANT, null, List.of(tc), null,
                Message.FINISH_TOOL_CALLS, false, 1);
    }

    /** tailBudget/ceiling 极小 + floor=0 → 仅保最后一轮，其余全入 head。 */
    private static SummaryCompactor.Llm compactor(SessionStore store, LlmClient llm) {
        return new SummaryCompactor.Llm(llm, store, new ModelLimit(200_000, 0, 2_000), "mock",
                0, 0, 0.0, 0.0, 1, 1);
    }

    @Test
    void head纳入arguments且已prune全文不入head() throws Exception {
        SessionStore store = new InMemorySessionStore();
        store.create("s1", "/tmp", "mock");
        String longOut = "y".repeat(5_000);
        store.appendMessage("s1", Message.user("u0", "goal: build X"));
        store.appendMessage("s1", toolCall("a0", "c0", "edit", "{\"file\":\"Foo.java\"}", "OK", null));
        store.appendMessage("s1", Message.observation("o0", "c0", "OK"));
        store.appendMessage("s1", Message.user("u1", "next"));
        store.appendMessage("s1", toolCall("a1", "c1", "bash", "{\"command\":\"mvn test\"}", longOut, 99L));
        store.appendMessage("s1", Message.observation("o1", "c1", longOut));
        store.appendMessage("s1", Message.user("u2", "last"));   // 最后一轮留 tail

        Capture llm = new Capture();
        compactor(store, llm).compact(Ctx.background(), "s1", new Task.Compaction(Ids.next(), true, false, "test"));

        String p = llm.prompt.get();
        assertTrue(p.contains("Foo.java"), "head 应含 edit 的文件路径参数: " + p);
        assertTrue(p.contains("mvn test"), "head 应含 bash 的命令参数");
        assertTrue(p.contains(HistoryFlattener.PRUNED), "已 prune 的 observation 应以占位符入 head");
        assertFalse(p.contains(longOut), "已 prune 的 5000 字符全文不应再被摘要消费");
    }

    @Test
    void 超长head头尾双保留_首部Goal不丢() throws Exception {
        SessionStore store = new InMemorySessionStore();
        store.create("s2", "/tmp", "mock");
        store.appendMessage("s2", Message.user("u0", "GOAL-ANCHOR " + "x".repeat(70_000)));
        store.appendMessage("s2", Message.user("u1", "TAIL-ANCHOR"));   // 最后一轮留 tail

        Capture llm = new Capture();
        compactor(store, llm).compact(Ctx.background(), "s2", new Task.Compaction(Ids.next(), true, false, "test"));

        String p = llm.prompt.get();
        assertTrue(p.contains("GOAL-ANCHOR"), "首部 Goal 锚点应保留（旧实现只留尾部会丢）");
        assertTrue(p.contains(dev.harnessj.common.prompts.SummaryPrompts.OMITTED_MIDDLE_MARK), "中段应打省略标记");
        assertTrue(p.length() < 70_000, "head 应被截断到预算内: len=" + p.length());
    }
}