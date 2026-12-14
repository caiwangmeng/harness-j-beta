package dev.harnessj.context;

import dev.harnessj.schema.Message;
import dev.harnessj.schema.Part;
import dev.harnessj.store.InMemorySessionStore;
import dev.harnessj.store.SessionStore;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 机械 prune 轨（两阶段）：候选总量 &lt; MIN_TOKENS 不动手；达标后从新到旧保护 protect 区、其余打 compactedAt。
 * 冷启动 ratio=0.5 → est = ceil(chars×0.5)。
 */
class PruneTest {

    private static Message user(String id) {
        return Message.user(id, "q-" + id);
    }

    private static Message toolOut(String id, String callId, int outLen) {
        Part.ToolCallPart tc = new Part.ToolCallPart(callId, "read", "{}",
                new Part.ToolState.Completed(1L, null, "y".repeat(outLen)));
        return new Message(id, Message.Role.ASSISTANT, null, List.of(tc), null,
                Message.FINISH_TOOL_CALLS, false, 1);
    }

    /** 读回某消息第一个工具 part 的 Completed 状态。 */
    private static Part.ToolState.Completed completed(SessionStore s, String sid, String msgId) {
        for (Message m : s.messages(sid)) {
            if (m.id().equals(msgId)) {
                return (Part.ToolState.Completed) ((Part.ToolCallPart) m.parts().get(0)).state();
            }
        }
        throw new AssertionError("missing message " + msgId);
    }

    private static SessionStore seed(List<Message> msgs) {
        SessionStore s = new InMemorySessionStore();
        s.create("s1", "/tmp", "m");
        for (Message m : msgs) s.appendMessage("s1", m);
        return s;
    }

    @Test
    void 候选不足MIN_TOKENS则完全不动手() {
        // skipTurns=1 → 唯一候选 a1 est=15000（30000×0.5）<= MIN 20000 → 一条都不标记。
        SessionStore s = seed(List.of(
                user("u1"), toolOut("a1", "c1", 30_000),
                user("u2"), toolOut("a2", "c2", 30_000),
                user("u3"), toolOut("a3", "c3", 30_000)));
        SummaryCompactor.prune(s, "s1", 100_000, 1);
        assertNull(completed(s, "s1", "a1").compactedAt(), "候选不足，a1 不应被标记");
    }

    @Test
    void 达标后保护最近区其余打标记() {
        // 4 轮，skipTurns=1 → 候选 {a2,a1}（各 est=25000，总 50000 > MIN 20000）。
        // protect=30000：从新到旧 a2(acc25000<=30000)保留，a1(acc50000>30000)标记。
        SessionStore s = seed(List.of(
                user("u1"), toolOut("a1", "c1", 50_000),
                user("u2"), toolOut("a2", "c2", 50_000),
                user("u3"), toolOut("a3", "c3", 50_000),
                user("u4"), toolOut("a4", "c4", 50_000)));
        SummaryCompactor.prune(s, "s1", 30_000, 1);

        assertNotNull(completed(s, "s1", "a1").compactedAt(), "最旧候选 a1 应被标记");
        assertNull(completed(s, "s1", "a2").compactedAt(), "a2 在保护区内");
        assertNull(completed(s, "s1", "a3").compactedAt(), "a3 属 skipTurns 跳过");
        assertNull(completed(s, "s1", "a4").compactedAt(), "a4 属最近轮跳过");
    }
}
