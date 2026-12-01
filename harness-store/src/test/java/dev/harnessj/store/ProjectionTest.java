package dev.harnessj.store;

import dev.harnessj.schema.Message;
import dev.harnessj.schema.Part;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProjectionTest {

    @Test
    void reordersAfterCompaction() {
        // 真实时序：旧历史 → 近期 tail → 压缩标记 → 摘要 → 续跑
        List<Message> all = new ArrayList<>();
        all.add(Message.user("u1", "旧请求"));        // 被压缩掉
        all.add(Message.assistant("a1").withFinish(Message.FINISH_STOP, null));
        all.add(Message.user("u2", "近期请求"));      // tail 起点
        all.add(Message.assistant("a2").withFinish(Message.FINISH_STOP, null));
        all.add(new Message("cm", Message.Role.USER, null,
                List.of(new Part.Text("What did we do so far?", true),
                        new Part.CompactionTask(true, false, true, "u2")), null, null, false, 1));
        all.add(new Message("sm", Message.Role.ASSISTANT, null, List.of(new Part.Text("SUMMARY", false)),
                null, Message.FINISH_STOP, true, 2));

        var out = Projection.workingMemory(all);
        assertEquals("cm", out.get(0).id(), "压缩标记在首");
        assertEquals("sm", out.get(1).id(), "摘要紧随");
        assertTrue(out.stream().anyMatch(m -> m.id().equals("u2")), "tail 保留");
        assertTrue(out.stream().noneMatch(m -> m.id().equals("u1")), "被压缩历史隐藏");
    }

    @Test
    void dropsLeadingOrphanObservation() {
        var out = Projection.workingMemory(List.of(Message.observation("o1", "ghost", "x"), Message.user("u1", "hi")));
        assertEquals(1, out.size());
    }
}
