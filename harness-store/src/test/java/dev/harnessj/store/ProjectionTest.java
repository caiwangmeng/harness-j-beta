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

    @Test
    void 降级标记无摘要时绝不截断历史() {
        // 无摘要服务路径：只落了一个 completed marker（tailStartId=null），其后没有 summary。
        // 旧实现会把 marker 之前的历史全部丢弃（t=marker）→ 直接失忆。修复后必须整段保留。
        List<Message> all = new ArrayList<>();
        all.add(Message.user("u1", "旧请求一"));
        all.add(Message.assistant("a1").withFinish(Message.FINISH_STOP, null));
        all.add(Message.user("u2", "旧请求二"));
        all.add(new Message("cm", Message.Role.USER, null,
                List.of(new Part.CompactionTask(true, false, true, null)), null, null, false, 1));
        all.add(Message.user("u3", "压缩后新消息"));

        var out = Projection.workingMemory(all);
        assertTrue(out.stream().anyMatch(m -> m.id().equals("u1")), "P0-1：无 summary 时 u1 不应被丢");
        assertTrue(out.stream().anyMatch(m -> m.id().equals("u2")), "P0-1：无 summary 时 u2 不应被丢");
        assertTrue(out.stream().anyMatch(m -> m.id().equals("u3")));
        // 有 summary 的降级（tailStartId 指向某条）才允许截断之前内容。
    }
}
