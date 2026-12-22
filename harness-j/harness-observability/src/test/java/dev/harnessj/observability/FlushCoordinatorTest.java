package dev.harnessj.observability;

import dev.harnessj.common.FlushDefaults;
import dev.harnessj.common.FlushScope;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 收尾编排器的<b>机制</b>测试（不含任何业务步骤）。
 *
 * <p>锁四条硬约束，它们各自对应一个线上会踩的事故：
 * <ol>
 *   <li>阶段序（观测件必须在 checkpoint 之前，否则 event 行留在 -wal 里没人搬）；</li>
 *   <li>总预算（超点必须跳步而不是继续跑 —— 收尾超窗就是被 kill -9，库会留半截 WAL）；</li>
 *   <li>PROCESS_EXIT 幂等（同一次退出里 onClose、shutdown hook、/api/shutdown 都会调）；</li>
 *   <li>步骤异常隔离（一个环节炸了不能带走其它环节的数据）。</li>
 * </ol>
 * 业务侧的端到端（真 store / 真 SQLite / 真日志文件）在 harness-cli 的 {@code FlushOnStopTest}。
 */
class FlushCoordinatorTest {

    /** 造一步：phase + 执行时往 trace 里记名字。 */
    private static FlushCoordinator.Step step(String name, int phase, Runnable body) {
        return new FlushCoordinator.Step() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public int phase() {
                return phase;
            }

            @Override
            public void run(FlushScope scope, long deadlineMs, String session) {
                body.run();
            }
        };
    }

    @Test
    void 执行序按阶段而不是按注册序() {
        // 装配点分散（IM 步骤要等挂载完才注册），注册序天然不可靠：故意倒着注册。
        List<String> order = new ArrayList<>();
        FlushCoordinator f = new FlushCoordinator(null, 1000, 1000);
        f.register(step("store", FlushCoordinator.Step.PHASE_STORE, () -> order.add("store")));
        f.register(step("log", FlushCoordinator.Step.PHASE_LOG_CLOSE, () -> order.add("log")));
        f.register(step("seal", FlushCoordinator.Step.PHASE_OBSERVE, () -> order.add("seal")));
        f.register(step("gate", FlushCoordinator.Step.PHASE_GATE, () -> order.add("gate")));

        assertTrue(f.flush(FlushScope.PROCESS_EXIT), "应真的跑了一轮");
        // 序：GATE(5) < OBSERVE(20) < STORE(60) < LOG_CLOSE(70)。
        // STORE 排在 LOG_CLOSE <b>之前</b>是有意的：checkpoint 自己会打一条 wal_checkpoint 日志，
        // 日志流先关掉那条留痕就只进控制台、进不了会话文件。
        assertEquals(List.of("gate", "seal", "store", "log"), order,
                "必须按 phase 升序执行，实际=" + order);
    }

    @Test
    void 报告落库发生在关流与checkpoint之前() {
        // 这是本次改动最硬的一条顺序要求：退出记录要写进 event 表，而 checkpoint 会把 WAL 搬进主库。
        // 报告晚于 checkpoint ⇒ "我已落库"这条证据本身不在主库里，重启后读不到（表现为"记录时有时没有"）。
        List<String> seen = new ArrayList<>();
        FlushCoordinator f = new FlushCoordinator(
                (scope, rep) -> seen.add("report:" + scope.tag + ":pending=" + rep.pending()),
                1000, 1000);
        f.register(step("seal", FlushCoordinator.Step.PHASE_OBSERVE, () -> seen.add("seal")));
        f.register(step("close", FlushCoordinator.Step.PHASE_LOG_CLOSE, () -> seen.add("close")));
        f.register(step("ckpt", FlushCoordinator.Step.PHASE_STORE, () -> seen.add("ckpt")));

        f.flush(FlushScope.PROCESS_EXIT);
        assertEquals(List.of("seal", "report:process-exit:pending=[ckpt, close]", "ckpt", "close"), seen,
                "报告必须排在 checkpoint/关流之前（否则退出记录本身不在主库里），"
                        + "且如实声明还没跑的步骤：" + seen);
    }

    @Test
    void 进程退出收尾只跑成一次() {
        AtomicInteger n = new AtomicInteger();
        FlushCoordinator f = new FlushCoordinator(null, 1000, 1000);
        f.register(step("once", FlushCoordinator.Step.PHASE_STORE, n::incrementAndGet));

        assertTrue(f.flush(FlushScope.PROCESS_EXIT), "第一次应执行");
        assertFalse(f.flush(FlushScope.PROCESS_EXIT), "第二次必须被幂等挡住（否则会写两条 process_exit 事件）");
        assertEquals(1, n.get(), "步骤只能跑一次，实际=" + n.get());
        assertTrue(f.exitFlushed(), "收尾状态要能被入口层读到");
    }

    @Test
    void 单轮收尾不受退出幂等影响() {
        // RUN_END 每轮都跑，绝不能被 exitFlushed 挡掉 —— 否则 serve 跑完第一轮之后
        // "每轮刷日志"就静默失效（最难发现的一类：功能在，只是再也不执行）。
        AtomicInteger run = new AtomicInteger();
        FlushCoordinator f = new FlushCoordinator(null, 1000, 1000);
        f.register(new FlushCoordinator.Step() {
            @Override
            public String name() {
                return "run";
            }

            @Override
            public void run(FlushScope scope, long deadlineMs, String session) {
                if (scope == FlushScope.RUN_END) run.incrementAndGet();
            }
        });
        f.flush(FlushScope.RUN_END);
        f.flush(FlushScope.PROCESS_EXIT);
        assertTrue(f.flush(FlushScope.RUN_END), "退出收尾之后仍允许 run-end（进程可能继续活着）");
        assertEquals(2, run.get(), "实际=" + run.get());
    }

    @Test
    void 超预算的步骤标skipped而不是无限等() {
        AtomicBoolean second = new AtomicBoolean();
        // 预算 200ms：第一步睡 400ms 把预算吃光（步骤自己不看 deadline，模拟"卡住的第三方"）。
        FlushCoordinator f = new FlushCoordinator(null, 200, 200);
        f.register(step("slow", FlushCoordinator.Step.PHASE_GATE, () -> {
            try {
                Thread.sleep(400);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }));
        f.register(step("late", FlushCoordinator.Step.PHASE_STORE, () -> second.set(true)));

        long t0 = System.currentTimeMillis();
        f.flush(FlushScope.PROCESS_EXIT);
        long cost = System.currentTimeMillis() - t0;
        assertFalse(second.get(), "预算用尽后不得再执行后续步骤（否则收尾会拖过 stop 脚本的强杀窗口）");
        assertTrue(f.lastReport().results().get(1).status().equals(FlushDefaults.STEP_SKIPPED_BUDGET),
                "跳过的步骤必须在报告里显式标出来，实际=" + f.lastReport().describe());
        assertTrue(cost < 900, "不应把两步的耗时叠加，实际=" + cost + "ms");
    }

    @Test
    void 一步抛异常不影响其它步骤() {
        AtomicBoolean reached = new AtomicBoolean();
        FlushCoordinator f = new FlushCoordinator(null, 1000, 1000);
        f.register(step("boom", FlushCoordinator.Step.PHASE_GATE, () -> {
            throw new IllegalStateException("模拟 store 写失败");
        }));
        f.register(step("after", FlushCoordinator.Step.PHASE_STORE, () -> reached.set(true)));

        f.flush(FlushScope.PROCESS_EXIT);
        assertTrue(reached.get(), "前一步抛 Error 级以外的异常也必须继续走完（否则退出记录永远不会落库）");
        FlushCoordinator.Report rep = f.lastReport();
        assertEquals(FlushDefaults.STEP_FAILED, rep.results().get(0).status());
        assertTrue(rep.results().get(0).error().contains("模拟 store 写失败"),
                "错误原因要进报告，实际=" + rep.results().get(0).error());
        assertTrue(rep.degraded(), "有失败步骤时必须标记降级，入口层据此打 WARN");
    }

    @Test
    void 报告回调自身失败不得中断收尾() {
        AtomicInteger n = new AtomicInteger();
        FlushCoordinator f = new FlushCoordinator((scope, rep) -> {
            throw new IllegalStateException("模拟 event 表写入炸了");
        }, 1000, 1000);
        f.register(step("work", FlushCoordinator.Step.PHASE_STORE, n::incrementAndGet));

        assertTrue(f.flush(FlushScope.PROCESS_EXIT), "报告落库失败不应让本轮 flush 判为没跑");
        assertEquals(1, n.get());
    }

    @Test
    void 同名步骤只保留最后一个() {
        // 重复装配（serve 里 mountIm 可能被重入、测试里多次 build）不能让一个动作跑两遍：
        // 两遍 checkpoint 会白烧预算，两遍关流会写两条尾行。
        AtomicInteger a = new AtomicInteger();
        AtomicInteger b = new AtomicInteger();
        FlushCoordinator f = new FlushCoordinator(null, 1000, 1000);
        f.register(step("dup", FlushCoordinator.Step.PHASE_STORE, a::incrementAndGet));
        f.register(step("dup", FlushCoordinator.Step.PHASE_STORE, b::incrementAndGet));
        f.flush(FlushScope.PROCESS_EXIT);
        assertEquals(0, a.get(), "旧实现不得再跑");
        assertEquals(1, b.get(), "同名步骤应替换而不是追加，实际=" + b.get());
        assertEquals(List.of("dup"), f.stepNames(), "实际=" + f.stepNames());
    }

    @Test
    void 无步骤时不算跑过也不置幂等位() {
        FlushCoordinator f = new FlushCoordinator(null, 1000, 1000);
        assertFalse(f.flush(FlushScope.PROCESS_EXIT), "没注册任何步骤时返回 false（装配自检据此发现漏装）");
        assertFalse(f.exitFlushed(), "没做成事不得占用退出幂等位，否则后面注册的步骤永远跑不到");
        // 补上步骤后仍能跑
        AtomicInteger n = new AtomicInteger();
        f.register(step("late", FlushCoordinator.Step.PHASE_STORE, n::incrementAndGet));
        assertTrue(f.flush(FlushScope.PROCESS_EXIT));
        assertEquals(1, n.get());
    }

    @Test
    void 两个退出收尾并发时只有一个真跑() throws Exception {
        AtomicInteger executed = new AtomicInteger();
        FlushCoordinator f = new FlushCoordinator(null, 2000, 1000);
        f.register(step("slow", FlushCoordinator.Step.PHASE_STORE, () -> {
            executed.incrementAndGet();
            try {
                Thread.sleep(150);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }));
        CountDownLatch start = new CountDownLatch(1);
        AtomicBoolean r1 = new AtomicBoolean();
        AtomicBoolean r2 = new AtomicBoolean();
        // 两条线程同时冲 PROCESS_EXIT：对应真实场景 onClose 与 shutdown hook 抢在同一次退出里跑。
        Thread t1 = new Thread(() -> {
            await(start);
            r1.set(f.flush(FlushScope.PROCESS_EXIT));
        });
        Thread t2 = new Thread(() -> {
            await(start);
            r2.set(f.flush(FlushScope.PROCESS_EXIT));
        });
        t1.start();
        t2.start();
        start.countDown();
        t1.join(3000);
        t2.join(3000);
        assertEquals(1, executed.get(), "收尾步骤必须只执行一次，实际=" + executed.get());
        assertEquals(1, (r1.get() ? 1 : 0) + (r2.get() ? 1 : 0),
                "应恰好一个线程报 true，实际 r1=" + r1.get() + " r2=" + r2.get());
    }

    @Test
    void 退出专用步骤在run档不得进报告() {
        // 回归点（实测踩过）：IM 摘除步骤漏判作用域，于是<b>每轮 run 结束都摘一次长连接</b>。
        // ImMount.unmount 不可逆（stopped 置位后不再重挂），结果服务答完第一句话，
        // 飞书侧就永久收不到消息 —— 全程不抛异常。更糟的是报告把它记成 done(0ms)，
        // 读报告的人以为"IM 已摘除"，而它其实什么都没做。
        // 现在作用域由 exitOnly → Step.applies 收口，不适用的步骤<b>不进报告</b>。
        AtomicInteger unmounted = new AtomicInteger();
        AtomicInteger sealed = new AtomicInteger();
        FlushCoordinator f = new FlushCoordinator(null, 1000, 1000);
        f.register(FlushCoordinator.exitOnly("im-unmount",
                FlushCoordinator.Step.PHASE_GATE, (d, sess) -> unmounted.incrementAndGet()));
        f.register(new FlushCoordinator.Step() {
            @Override
            public String name() {
                return "timing-seal";
            }

            @Override
            public void run(FlushScope scope, long deadlineMs, String session) {
                sealed.incrementAndGet();
            }
        });

        f.flush(FlushScope.RUN_END, "web-1");
        assertEquals(0, unmounted.get(), "退出专用动作绝不能在单轮收尾里被执行");
        assertEquals(1, sealed.get(), "两档共用的动作应照常执行");
        List<String> runSteps = f.lastReport().results().stream()
                .map(FlushCoordinator.Result::name).toList();
        assertEquals(List.of("timing-seal"), runSteps,
                "不适用的步骤不得出现在报告里（否则 done(0ms) 会骗人），实际=" + runSteps);

        f.flush(FlushScope.PROCESS_EXIT);
        assertEquals(1, unmounted.get(), "退出档必须执行");
        List<String> exitSteps = f.lastReport().results().stream()
                .map(FlushCoordinator.Result::name).toList();
        assertEquals(List.of("im-unmount", "timing-seal"), exitSteps,
                "退出档两步都要在，实际=" + exitSteps);
    }

    @Test
    void 作用域判定抛异常时按适用处理() {
        // 自定义 applies 抛异常不能让 checkpoint/关流这类必做动作静默消失，
        // 宁可多跑一步（步骤内部还有一层异常隔离）。
        AtomicInteger n = new AtomicInteger();
        FlushCoordinator f = new FlushCoordinator(null, 1000, 1000);
        f.register(new FlushCoordinator.Step() {
            @Override
            public String name() {
                return "boom-scope";
            }

            @Override
            public boolean applies(FlushScope scope) {
                throw new IllegalStateException("模拟自定义判定炸了");
            }

            @Override
            public void run(FlushScope scope, long deadlineMs, String session) {
                n.incrementAndGet();
            }
        });
        assertTrue(f.flush(FlushScope.PROCESS_EXIT));
        assertEquals(1, n.get(), "判定失败应按\"适用\"处理，实际=" + n.get());
    }

    private static void await(CountDownLatch l) {
        try {
            l.await();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void 单会话run收尾只把session传给步骤() {
        AtomicReference<String> got = new AtomicReference<>();
        FlushCoordinator f = new FlushCoordinator(null, 1000, 1000);
        f.register(new FlushCoordinator.Step() {
            @Override
            public String name() {
                return "capture";
            }

            @Override
            public void run(FlushScope scope, long deadlineMs, String session) {
                got.set(scope.tag + "/" + session);
            }
        });
        f.flush(FlushScope.RUN_END, "web-42");
        assertEquals("run-end/web-42", got.get(),
                "session 必须作为参数传给步骤：RUN_END 只能封这个会话，别的会话还在跑");
        f.flush(FlushScope.PROCESS_EXIT);
        assertEquals("process-exit/null", got.get(), "进程退出档 session 恒为 null＝全量");
    }
}
