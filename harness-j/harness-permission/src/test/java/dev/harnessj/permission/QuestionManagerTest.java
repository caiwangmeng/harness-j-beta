package dev.harnessj.permission;

import dev.harnessj.ctx.Ctx;
import dev.harnessj.event.EventBus;
import dev.harnessj.event.Events;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 提问必须「收齐全部问题才唤醒」——曾经一次 {@code resolve} 就 complete，用户点完第 1 题
 * 引擎就带着半截答案继续跑（其余题在模型侧变成 "(无回答)"），即"页面没等答完就开始"。
 */
class QuestionManagerTest {

    private static final String THREE = "[{\"question\":\"选A?\"},{\"question\":\"选B?\"},{\"question\":\"选C?\"}]";

    /** 起一个等待线程，把 ask 的结果/异常收到 ref 里；woke 标记是否被唤醒。 */
    private static Thread waiting(QuestionManager qm, String id, String sid, String qs, long timeoutMs,
                                 AtomicReference<List<String>> got, AtomicBoolean woke) {
        Thread t = new Thread(() -> {
            try {
                got.set(qm.ask(Ctx.background(), id, sid, qs, timeoutMs));
                woke.set(true);
            } catch (InterruptedException bad) {
                got.set(List.of("interrupted:" + bad.getMessage()));
            }
        });
        t.start();
        return t;
    }

    @Test
    void 答齐全部问题才唤醒且按题序回灌() throws Exception {
        EventBus bus = new EventBus();
        QuestionManager qm = new QuestionManager(bus);
        AtomicReference<List<String>> got = new AtomicReference<>();
        AtomicBoolean woke = new AtomicBoolean();
        Thread t = waiting(qm, "r1", "s1", THREE, 5_000, got, woke);
        Thread.sleep(200);

        assertFalse(qm.resolve("r1", List.of("甲")), "只答第 1 题不得放行");
        assertFalse(qm.resolve("r1", List.of("", "乙")), "补第 2 题（按题序对齐）仍不得放行");
        assertFalse(woke.get(), "引擎线程必须还挂着");
        assertEquals(1, qm.remaining("r1"), "还差 1 题");

        var snap = qm.snapshot("s1");
        assertEquals(1, snap.size(), "挂起提问可被 /api/pending 重放");
        assertEquals(3, snap.get(0).total());
        assertEquals(2, snap.get(0).answered());
        assertTrue(qm.snapshot("别的会话").isEmpty(), "snapshot 按会话隔离");

        assertTrue(qm.resolve("r1", List.of("", "", "丙")), "答完最后一题才唤醒");
        t.join(3_000);
        assertTrue(woke.get());
        assertEquals(List.of("甲", "乙", "丙"), got.get(), "答案按题序对齐，不能错位");
    }

    @Test
    void 重复提交不会抹掉已记录的答案() throws Exception {
        QuestionManager qm = new QuestionManager(new EventBus());
        AtomicReference<List<String>> got = new AtomicReference<>();
        AtomicBoolean woke = new AtomicBoolean();
        Thread t = waiting(qm, "r2", "s2", THREE, 5_000, got, woke);
        Thread.sleep(200);
        qm.resolve("r2", List.of("甲"));
        qm.resolve("r2", List.of("甲改"));          // 同槽位覆写
        qm.resolve("r2", List.of("", "", ""));      // 空值提交：视为未答，不得清空别人
        assertFalse(woke.get());
        assertEquals(List.of("甲改", "", ""), qm.snapshot("s2").get(0).answers());
        assertTrue(qm.resolve("r2", List.of("", "乙", "丙")));
        t.join(3_000);
        assertEquals(List.of("甲改", "乙", "丙"), got.get());
    }

    @Test
    void answerNext顺序补位供CLI逐条作答() throws Exception {
        QuestionManager qm = new QuestionManager(new EventBus());
        AtomicReference<List<String>> got = new AtomicReference<>();
        AtomicBoolean woke = new AtomicBoolean();
        Thread t = waiting(qm, "r3", "s3", THREE, 5_000, got, woke);
        Thread.sleep(200);
        assertFalse(qm.answerNext("r3", "一"));
        assertEquals(2, qm.remaining("r3"));
        assertFalse(qm.answerNext("r3", "二"));
        assertTrue(qm.answerNext("r3", "三"));
        t.join(3_000);
        assertEquals(List.of("一", "二", "三"), got.get());
    }

    @Test
    void 问题条数口径与工具回灌下标一致() throws Exception {
        QuestionManager qm = new QuestionManager(new EventBus());
        AtomicReference<List<String>> got = new AtomicReference<>();
        AtomicBoolean woke = new AtomicBoolean();
        // 空数组/非法 JSON 都必须兜底成 1 题：算少了会把半截答案当"已答完"提前放行
        Thread t = waiting(qm, "r4", "s4", "[]", 5_000, got, woke);
        Thread.sleep(200);
        assertTrue(qm.answerNext("r4", "唯一答案"), "空 questions 兜底 1 题，一次即放行");
        t.join(3_000);
        assertEquals(List.of("唯一答案"), got.get());

        QuestionManager qm2 = new QuestionManager(new EventBus());
        AtomicReference<List<String>> got2 = new AtomicReference<>();
        AtomicBoolean woke2 = new AtomicBoolean();
        Thread t2 = waiting(qm2, "r5", "s5", "{坏 JSON", 5_000, got2, woke2);
        Thread.sleep(200);
        assertTrue(qm2.resolve("r5", List.of("OK")), "非法 JSON 同样按 1 题处理");
        t2.join(3_000);
        assertTrue(woke2.get());
    }

    @Test
    void 超时但已答部分应回灌而非整轮作废() throws Exception {
        EventBus bus = new EventBus();
        QuestionManager qm = new QuestionManager(bus);
        AtomicReference<List<String>> got = new AtomicReference<>();
        AtomicBoolean woke = new AtomicBoolean();
        AtomicReference<String> mode = new AtomicReference<>();
        bus.subscribe(Events.QuestionReplied.class, e -> mode.set(e.mode() + "@" + e.sessionId()));
        Thread t = waiting(qm, "r6", "s6", THREE, 1_200, got, woke);
        Thread.sleep(200);
        assertFalse(qm.resolve("r6", List.of("只答了这个")));
        t.join(4_000);
        // 人已答了 1 题：把已答的回灌（未答留空由 QuestionTool 标 "(无回答)"），比抛错废掉整轮划算
        assertTrue(woke.get(), "超时后带已答部分返回，而不是抛 InterruptedException 扔掉的整轮");
        assertEquals(3, got.get().size(), "槽位数必须等于问题数，否则下标错位");
        assertEquals("只答了这个", got.get().get(0));
        assertEquals("timeout@s6", mode.get(), "超时也要发 QuestionReplied（带 sessionId），否则前端留僵尸按钮");
    }

    @Test
    void 完全没答仍按超时抛错不无限挂起() {
        QuestionManager qm = new QuestionManager(new EventBus());
        long t0 = System.currentTimeMillis();
        assertThrows(InterruptedException.class, () -> qm.ask(Ctx.background(), "r7", "s7", THREE, 800));
        assertTrue(System.currentTimeMillis() - t0 < 3_000);
        assertTrue(qm.snapshot("s7").isEmpty(), "超时后不得残留在 pending 里");
    }

    @Test
    void cancelSession立刻唤醒等待线程() throws Exception {
        QuestionManager qm = new QuestionManager(new EventBus());
        AtomicReference<List<String>> got = new AtomicReference<>();
        AtomicBoolean woke = new AtomicBoolean();
        Thread t = waiting(qm, "r8", "s8", THREE, 8_000, got, woke);
        Thread.sleep(200);
        assertEquals(1, qm.cancelSession("s8", "任务已停止"), "/api/stop 要能清掉挂起提问");
        t.join(3_000);
        assertFalse(woke.get(), "取消是异常结束，不是答完");
        assertTrue(got.get().get(0).startsWith("interrupted"), "等待线程立刻抛错，run 才能真正结束");
        assertTrue(qm.snapshot("s8").isEmpty());
    }

    @Test
    void 终结后重复resolve幂等且不会误放行新提问() throws Exception {
        QuestionManager qm = new QuestionManager(new EventBus());
        AtomicReference<List<String>> got = new AtomicReference<>();
        AtomicBoolean woke = new AtomicBoolean();
        Thread t = waiting(qm, "r9", "s9", THREE, 5_000, got, woke);
        Thread.sleep(200);
        assertTrue(qm.resolve("r9", List.of("甲", "乙", "丙")));
        t.join(3_000);
        assertFalse(qm.resolve("r9", List.of("甲", "乙", "丙")), "已终结的提问再提交返回 false（页面据此收卡）");
        assertEquals(0, qm.remaining("r9"));
    }
}
