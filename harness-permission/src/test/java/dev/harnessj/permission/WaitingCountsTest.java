package dev.harnessj.permission;

import dev.harnessj.ctx.Ctx;
import dev.harnessj.event.EventBus;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 侧栏"在等你"角标的数据源：挂起项按会话聚合。
 *
 * <p>必须是<b>一次遍历</b>得出全量计数——入口层要同时喂 /api/sessions 与 /api/waiting，
 * 而后者被前端几秒一次轮询；若实现成"逐会话查"，每轮就是 N 次全表扫描。
 */
class WaitingCountsTest {

    @Test
    void 提问按会话聚合() throws Exception {
        QuestionManager qm = new QuestionManager(new EventBus());
        String qs = "[{\"question\":\"a\"},{\"question\":\"b\"}]";
        AtomicReference<Thread> t1 = new AtomicReference<>();
        Thread a = ask(qm, "qa1", "sA", qs);
        Thread b = ask(qm, "qa2", "sA", qs);
        Thread c = ask(qm, "qc1", "sB", qs);
        t1.set(a);
        a.start();
        b.start();
        c.start();
        Thread.sleep(250);

        Map<String, Integer> counts = qm.counts();
        assertEquals(2, counts.get("sA"), "会话 A 有 2 条待答提问");
        assertEquals(1, counts.get("sB"), "会话 B 有 1 条");
        assertEquals(2, qm.pendingCount("sA"));
        assertEquals(1, qm.pendingCount("sB"));
        assertEquals(3, qm.pendingCount(null), "空 sessionId = 全部会话");

        // 答完一条 → 计数立刻掉，角标才会熄
        qm.resolve("qa1", List.of("1", "2"));
        Thread.sleep(100);
        assertEquals(1, qm.counts().get("sA"));
        qm.resolve("qa2", List.of("1", "2"));
        qm.resolve("qc1", List.of("1", "2"));
        a.join(3_000);
        b.join(3_000);
        c.join(3_000);
        assertTrue(qm.counts().isEmpty(), "全部答完不得残留计数（否则角标永久亮着）");
    }

    @Test
    void 取消后计数归零() throws Exception {
        QuestionManager qm = new QuestionManager(new EventBus());
        Thread t = ask(qm, "qx1", "sX", "[{\"question\":\"a\"}]");
        t.start();
        Thread.sleep(250);
        assertEquals(1, qm.counts().get("sX"));
        assertEquals(1, qm.cancelSession("sX", "任务已停止"));
        t.join(3_000);
        assertTrue(qm.counts().isEmpty());
    }

    @Test
    void 审批按会话聚合并含子智能体会话() throws Exception {
        ApprovalManager am = new ApprovalManager(new EventBus());
        Thread t1 = askApproval(am, "pa1", "sP");
        Thread t2 = askApproval(am, "pa2", "sub-child1");
        t1.start();
        t2.start();
        Thread.sleep(250);

        Map<String, Integer> c = am.counts();
        assertEquals(1, c.get("sP"));
        // 子智能体复用同一个 ApprovalManager，其挂起审批只能以 sub-* 为 key 出现；
        // Session 无 parentSessionId 可回溯，所以由入口层单列 orphan 而不是折算到父会话。
        assertEquals(1, c.get("sub-child1"), "sub-* 的挂起审批必须可见，不能静默丢掉");
        assertEquals(1, am.pendingCount("sP"));
        assertEquals(2, am.pendingCount(null));
        assertEquals(2, am.pendingCount());

        am.resolve("pa1", ApprovalManager.Reply.APPROVE_ONCE, null);
        am.resolve("pa2", ApprovalManager.Reply.APPROVE_ONCE, null);
        t1.join(3_000);
        t2.join(3_000);
        assertTrue(am.counts().isEmpty());
    }

    private static Thread ask(QuestionManager qm, String id, String sid, String qs) {
        return new Thread(() -> {
            try {
                qm.ask(Ctx.background(), id, sid, qs, 8_000);
            } catch (InterruptedException ignored) {
                // 取消/拒绝路径
            }
        });
    }

    private static Thread askApproval(ApprovalManager am, String id, String sid) {
        return new Thread(() -> am.request(Ctx.background(), id, sid, "bash", "rm -rf /tmp/x", "高危", 8_000));
    }
}
