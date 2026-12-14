package dev.harnessj.llm;

import dev.harnessj.schema.Message;
import dev.harnessj.schema.Part;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HistoryFlattenerTest {

    @Test
    void synthesizesInterruptedToolResult() {
        Message assist = new Message("a1", Message.Role.ASSISTANT, null,
                List.of(new Part.ToolCallPart("c1", "bash", "{}", new Part.ToolState.Running(1))),
                null, null, false, 1);
        var out = HistoryFlattener.normalize(List.of(assist));
        assertEquals(2, out.size());
        assertTrue(out.get(1).isObservation());
        assertTrue(out.get(1).text().contains("interrupted"));
    }

    @Test
    void dropsOrphanObservation() {
        Message orphan = Message.observation("o1", "ghost", "x");
        var out = HistoryFlattener.normalize(List.of(orphan, Message.user("u1", "hi")));
        assertEquals(1, out.size());
    }

    @Test
    void rendersPrunedOutput() {
        Message a = new Message("a1", Message.Role.ASSISTANT, null,
                List.of(new Part.ToolCallPart("c1", "bash", "{}", new Part.ToolState.Completed(1, 9L, "huge"))),
                null, null, false, 1);
        var out = HistoryFlattener.normalize(List.of(a, Message.observation("o1", "c1", "huge")));
        assertTrue(out.stream().filter(Message::isObservation).anyMatch(m -> m.text().equals(HistoryFlattener.PRUNED)));
    }

    @Test
    void rendersPrunedFailedError() {
        Message a = new Message("a1", Message.Role.ASSISTANT, null,
                List.of(new Part.ToolCallPart("c1", "bash", "{}",
                        new Part.ToolState.Failed(1, "huge stacktrace", false, 9L))),
                null, null, false, 1);
        var out = HistoryFlattener.normalize(List.of(a, Message.observation("o1", "c1", "huge stacktrace")));
        assertTrue(out.stream().filter(Message::isObservation).anyMatch(m -> m.text().equals(HistoryFlattener.PRUNED)),
                "Failed 错误输出打 compactedAt 后同样渲染为占位符");
    }

    @Test
    void dropsEmptyAssistantPlaceholder() {
        var out = HistoryFlattener.normalize(List.of(Message.assistant("a1"), Message.user("u1", "x")));
        assertEquals(1, out.size());
    }
}
