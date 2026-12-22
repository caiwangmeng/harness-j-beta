package dev.harnessj.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.harnessj.common.FlushDefaults;
import dev.harnessj.common.FlushScope;
import dev.harnessj.ctx.Ctx;
import dev.harnessj.event.EventBus;
import dev.harnessj.event.Events;
import dev.harnessj.observability.FlushCoordinator;
import dev.harnessj.observability.RunLedger;
import dev.harnessj.observability.TimingCollector;
import dev.harnessj.store.InMemorySessionStore;
import dev.harnessj.store.SessionStore;
import dev.harnessj.store.SqliteSessionStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * "进程 stop 时把所有数据落库"的端到端验证。
 *
 * <p><b>为什么必须打到装配入口</b>（与 {@link TimingWiringTest} 同一个理由）：本次需求的失效模式
 * 不是"某个方法算错"，而是<b>接线漏了</b> —— 步骤没注册、注册顺序错、或某个入口压根没调 flush。
 * 只测 FlushCoordinator 的机制永远绿，而线上照样少数据。所以这里从 {@code Assemble.build}
 * 装真 store（SQLite）+ 真采集器打通到落库结果。
 *
 * <p>断言口径都是"翻库能查到什么"，而不是"方法返回了什么"：需求验收方式就是
 * 停服之后拿 sqlite 工具读库，能看到退出记录、能看到最后一次运行的耗时分解。
 */
class FlushOnStopTest {

    private static final ObjectMapper M = new ObjectMapper();

    @TempDir
    Path dir;

    private Assemble.Options sqliteOpts(String sid) {
        Assemble.Options o = new Assemble.Options();
        o.dir = dir;
        o.session = sid;
        o.provider = "mock";
        o.noSnapshot = true;
        o.yolo = true;
        o.turns = 4;
        return o;
    }

    // ---------- 装配自检 ----------

    @Test
    void 装配后收尾出口必须带上全部落库步骤() {
        Assemble.App app = Assemble.build(sqliteOpts("stop-1"));
        try {
            assertNotNull(app.flusher(), "App.flusher() 不得为 null —— 漏装就是 stop 时谁都不落库");
            assertNotNull(app.ledger(), "App.ledger() 不得为 null —— 漏装就不知道还有几个 run 在跑");
            List<String> steps = app.flusher().stepNames();
            for (String must : List.of("quiesce-runs", "timing-seal", "runlog-flush",
                    "runlog-close", "store-checkpoint")) {
                assertTrue(steps.contains(must), "收尾步骤缺失 " + must + "，实际=" + steps);
            }
            // 序：checkpoint 必须<b>最后</b>（前面各步都会写 event），且在关日志流之前
            //（checkpoint 自己要打日志）。这两条颠倒了都不会报错，只会静默少数据。
            int ckpt = steps.indexOf("store-checkpoint");
            int seal = steps.indexOf("timing-seal");
            int runlogClose = steps.indexOf("runlog-close");
            assertTrue(seal < ckpt, "计时封存必须在 checkpoint 之前，否则那条 run_timing 留在 -wal 里没人搬：" + steps);
            assertTrue(ckpt < runlogClose, "checkpoint 必须在关日志流之前（它自己要有日志可打）：" + steps);
            assertTrue(steps.indexOf("quiesce-runs") < seal,
                    "必须先在途 run 停下来再封现场，否则会把还在涨的现场封成假数据：" + steps);
        } finally {
            app.onClose().run();
        }
    }

    @Test
    void 单轮收尾的报告只含两档共用的步骤() {
        // 钉住"报告不撒谎"这条口径（见 FlushCoordinator.Step#applies）：退出专用动作
        // （摘 IM、关日志流、关库、checkpoint）在 run-end 档必须<b>整条消失</b>，
        // 而不是留一条 done(0ms) 让人以为做了。实测踩过：run-end 报告里出现 im-unmount=done，
        // 而那次真的把飞书长连接摘掉了（unmount 不可逆），第二句话起 IM 侧永久静默。
        Assemble.App app = Assemble.build(sqliteOpts("stop-runscope"));
        try {
            app.flusher().flush(FlushScope.RUN_END, "stop-runscope");
            FlushCoordinator.Report rep = app.flusher().lastReport();
            assertNotNull(rep, "run-end 也必须产出报告");
            List<String> names = rep.results().stream()
                    .map(FlushCoordinator.Result::name).toList();
            assertEquals(List.of("timing-seal", "runlog-flush"), names,
                    "run-end 只该做\"封观测 + 刷日志\"两件事，实际=" + names);
            for (String forbid : List.of("im-unmount", "quiesce-runs", "store-checkpoint",
                    "runlog-close")) {
                assertFalse(names.contains(forbid), "退出专用步骤 " + forbid + " 不得进 run-end 报告：" + names);
            }
        } finally {
            app.onClose().run();
        }
    }

    // ---------- 观测数据落库 ----------

    @Test
    void 没发RunDone的运行在stop时也必须落一条耗时() throws Exception {
        // 这是本次需求的核心场景之一：run 被 SIGTERM/Error 打断而没走 RunDone，
        // 原实现里那次运行在库中<b>一条记录都没有</b>，恰是最该留证据的一次。
        EventBus bus = new EventBus();
        InMemorySessionStore store = new InMemorySessionStore();
        store.create("s-seal", dir.toString(), "mock");
        TimingCollector tc = new TimingCollector(bus, store);
        tc.attach();
        FlushCoordinator f = new FlushCoordinator(null, 1000, 1000);
        f.register(new FlushCoordinator.Step() {
            @Override
            public String name() {
                return "timing-seal";
            }

            @Override
            public int phase() {
                return FlushCoordinator.Step.PHASE_OBSERVE;
            }

            @Override
            public void run(FlushScope scope, long deadlineMs, String session) {
                tc.sealUnfinished(session, scope.tag, 0);
            }
        });

        bus.publish(new Events.RunStarted("s-seal", dir.toString(), "跑一半被停"));
        // 不 publish RunDone，直接收尾
        assertTrue(f.flush(FlushScope.PROCESS_EXIT));
        List<String> rows = store.recentEventPayloads("s-seal", TimingCollector.EV_RUN, 10);
        assertEquals(1, rows.size(), "被打断的 run 必须补出一条 run_timing，实际=" + rows.size());
        JsonNode n = M.readTree(rows.get(0));
        assertEquals("process-exit", n.get("sealedBy").asText(), "必须标明是收尾补的，实际=" + n);
        // canConvertToLong 而不是 isLong：Jackson 对小整数（totalMs=1）给的是 IntNode，
        // isLong() 为 false —— 那不代表字段缺失。用 isLong 断等于把测试写成"必须慢到四位数量级"。
        assertTrue(n.get("startedAt").canConvertToLong() && n.get("totalMs").canConvertToLong(),
                "封存记录要带完整分解字段，实际=" + n);
        assertTrue(n.get("endedAt").canConvertToLong(),
                "封存必须留下结束时刻，否则算不出这一轮拖了多久：" + n);
        assertTrue(n.get("inFlight").isArray(), "必须带在途工具清单（停在哪条命令上），实际=" + n);

        // 幂等：同一次退出里第二次 flush 不得再补一条（onClose 与 shutdown hook 都会调）
        FlushCoordinator f2 = new FlushCoordinator(null, 1000, 1000);
        f2.register(new FlushCoordinator.Step() {
            @Override
            public String name() {
                return "timing-seal";
            }

            @Override
            public void run(FlushScope scope, long deadlineMs, String session) {
                tc.sealUnfinished(session, scope.tag, 0);
            }
        });
        f2.flush(FlushScope.PROCESS_EXIT);
        assertEquals(1, store.recentEventPayloads("s-seal", TimingCollector.EV_RUN, 10).size(),
                "现场封存一次就该摘干净，重复 flush 不得写出第二条");
    }

    @Test
    void 单轮收尾只封自己那个会话() {
        // serve 是多会话并发的：RUN_END 若把<b>别的</b>会话还在涨的现场一起封掉，
        // 那个会话之后正常结束又会写一条 —— 同一轮出现两条耗时，页面数字翻倍。
        EventBus bus = new EventBus();
        InMemorySessionStore store = new InMemorySessionStore();
        store.create("a", dir.toString(), "mock");
        store.create("b", dir.toString(), "mock");
        TimingCollector tc = new TimingCollector(bus, store).attach();
        bus.publish(new Events.RunStarted("a", dir.toString(), "q"));
        bus.publish(new Events.RunStarted("b", dir.toString(), "q"));

        tc.sealUnfinished("a", FlushScope.RUN_END.tag, 0);
        assertEquals(1, store.recentEventPayloads("a", TimingCollector.EV_RUN, 10).size(),
                "a 应被封（它没走 RunDone）");
        assertEquals(0, store.recentEventPayloads("b", TimingCollector.EV_RUN, 10).size(),
                "b 还在跑，绝不能被别的会话的收尾顺手封掉");

        // b 正常收尾 → 只有一条，且不带 sealedBy
        bus.publish(new Events.RunDone("b", "natural", 1, 0d, 0L, 0L, null));
        List<String> bs = store.recentEventPayloads("b", TimingCollector.EV_RUN, 10);
        assertEquals(1, bs.size(), "正常结束只该有一条，实际=" + bs.size());
        assertFalse(bs.get(0).contains("sealedBy"), "自然收尾的记录不该带封存标记：" + bs.get(0));
    }

    // ---------- 台账：谁在跑、要不要等 ----------

    @Test
    void 台账按RunDone摘除并在预算内等收尾() throws Exception {
        EventBus bus = new EventBus();
        RunLedger ledger = new RunLedger(bus).attach();
        bus.publish(new Events.RunStarted("s1", dir.toString(), "q"));
        bus.publish(new Events.RunStarted("sub-s1", dir.toString(), "子任务不算独立进程边界"));
        assertEquals(List.of("s1"), ledger.liveSessions(),
                "子会话不得计入（它随父 run 一起结束），实际=" + ledger.liveSessions());

        AtomicInteger cancelled = new AtomicInteger();
        ledger.bindCancel(sid -> cancelled.incrementAndGet());
        // run 线程模拟"被取消后自己走完 finally 落库再发 RunDone"
        Thread run = Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(120);
            } catch (InterruptedException ignore) {
            }
            bus.publish(new Events.RunDone("s1", "cancelled:process-stop", 1, 0d, 0L, 0L, null));
        });
        List<String> left = ledger.settle(System.currentTimeMillis() + 2000);
        assertTrue(left.isEmpty(), "应在预算内等到干净收尾，实际仍在途=" + left);
        assertEquals(1, cancelled.get(), "取消动作必须被调用（否则 run 不会停）");
        run.join(2000);
        assertEquals(0, ledger.liveCount(), "RunDone 后现场必须清空，实际=" + ledger.liveSessions());
    }

    @Test
    void 等不到也必须返回而不是把退出拖死() {
        // 预算只有 150ms 而 run 不结束：settle 必须到点返回"仍在途的清单"，
        // 让 flush 继续往下走（封存 + checkpoint）。这里若无限等，表现就是 stop 脚本 kill -9。
        EventBus bus = new EventBus();
        RunLedger ledger = new RunLedger(bus).attach();
        bus.publish(new Events.RunStarted("stuck", dir.toString(), "q"));
        long t0 = System.currentTimeMillis();
        List<String> left = ledger.settle(t0 + 150);
        long cost = System.currentTimeMillis() - t0;
        assertEquals(List.of("stuck"), left, "没收尾的会话必须被报出来，实际=" + left);
        assertTrue(cost < 1200, "不得拖过预算，实际=" + cost + "ms");
    }

    @Test
    void 没有取消动作时台账只等不催() {
        // CLI 单次 run 的收尾没有 canceller（引擎的 Ctx 在 Main 局部变量里）。
        // 不能因为拿不到 canceller 就 NPE —— 收尾链路任何一处抛出来都是"停不干净"。
        EventBus bus = new EventBus();
        RunLedger ledger = new RunLedger(bus).attach();
        bus.publish(new Events.RunStarted("s1", dir.toString(), "q"));
        List<String> left = ledger.settle(System.currentTimeMillis() + 60);
        assertEquals(List.of("s1"), left, "只等不催，到点原样报回来");
    }

    @Test
    void 工具跑到一半被停时封存记录必须带在途清单() throws Exception {
        // 这条断的是"停服时最想知道的那件事"：那次运行<b>卡在哪条命令上</b>。
        // 在飞工具刻意不补 tool_timing —— 真实执行区间只有 after 切面给得出，编出来的 ms
        // 会被页面当成实测值消费（比没数更坏）。所以把 callId + 已跑时长带进 run_timing
        // 的 inFlight 字段，事后可指认。同时封存必须清掉在飞登记，否则 tick 会给
        // 一个已结束会话每秒推心跳（页面表现为"停服后又冒出 in-flight"）。
        EventBus bus = new EventBus();
        InMemorySessionStore store = new InMemorySessionStore();
        store.create("s-stuck", dir.toString(), "mock");
        TimingCollector tc = new TimingCollector(bus, store).attach();
        bus.publish(new Events.RunStarted("s-stuck", dir.toString(), "跑一条慢命令"));
        tc.before(new dev.harnessj.tool.ToolMiddleware.Call(
                dev.harnessj.ctx.Ctx.background(), "s-stuck", "c-slow", "bash"), null, dir);
        // 不发 RunDone（模拟 SIGTERM 打断），直接收尾
        assertEquals(1, tc.sealUnfinished("s-stuck", FlushScope.PROCESS_EXIT.tag, 0), "应封 1 条");

        List<String> rows = store.recentEventPayloads("s-stuck", TimingCollector.EV_RUN, 10);
        assertEquals(1, rows.size(), "被打断的运行必须补一条，实际=" + rows.size());
        JsonNode n = M.readTree(rows.get(0));
        assertEquals("process-exit", n.get("sealedBy").asText(), "实际=" + n);
        JsonNode fly = n.get("inFlight");
        assertTrue(fly.isArray() && fly.size() == 1, "在途工具必须被带出来，实际=" + fly);
        assertEquals("bash", fly.get(0).get("tool").asText(), "实际=" + fly);
        assertEquals("c-slow", fly.get(0).get("callId").asText(),
                "callId 是事后回查那条调用的唯一钥匙，实际=" + fly);
        assertTrue(fly.get(0).get("elapsedMs").asLong() >= 0, "实际=" + fly);

        // 封存后在飞登记必须清空（否则心跳线程继续给已结束的会话推 ToolTick）
        assertEquals("[]", tc.inFlightJson("s-stuck"),
                "封存应顺带摘掉在飞登记，避免收尾后仍推心跳");
        // 现场也已摘除：第二次封存是 0 条（幂等）
        assertEquals(0, tc.sealUnfinished("s-stuck", FlushScope.PROCESS_EXIT.tag, 0),
                "同一次退出不得封两遍");
        assertEquals(1, store.recentEventPayloads("s-stuck", TimingCollector.EV_RUN, 10).size(),
                "run_timing 不得重复");
    }

    @Test
    void 单轮收尾不得取消别的会话() {
        // 正确性红线（比少落一条观测严重）：serve 多会话并发，A 答完话触发 run-end 收尾，
        // 若那一步去"取消所有在途 run"，B 正在跑的那一轮会被中途打断 ——
        // 页面表现为 B 莫名其妙提前结束，且没有任何报错。
        // quiesce-runs 由 FlushCoordinator.exitOnly 限定只在进程退出档跑，本条钉住这个约束。
        EventBus bus = new EventBus();
        RunLedger ledger = new RunLedger(bus).attach();
        List<String> cancelled = new ArrayList<>();
        ledger.bindCancel(cancelled::add);
        FlushCoordinator f = new FlushCoordinator(null, 1000, 1000);
        f.register(FlushCoordinator.exitOnly("quiesce-runs",
                FlushCoordinator.Step.PHASE_QUIESCE, (d, sess) -> ledger.settle(d)));
        f.register(new FlushCoordinator.Step() {
            @Override
            public String name() {
                return "timing-seal";
            }

            @Override
            public void run(FlushScope scope, long deadlineMs, String session) {
                // 模拟 Assemble 里那步：run-end 会带 session 进来
            }
        });

        bus.publish(new Events.RunStarted("A", dir.toString(), "q"));
        bus.publish(new Events.RunStarted("B", dir.toString(), "q"));
        // A 答完话 → run-end 收尾。此刻 live 里只剩 B（A 的 RunDone 已把现场摘掉）。
        bus.publish(new Events.RunDone("A", "natural", 1, 0d, 0L, 0L, null));
        f.flush(FlushScope.RUN_END, "A");
        assertTrue(cancelled.isEmpty(),
                "run-end 绝不能取消任何 run，尤其不能顺手中断仍在跑的 B；实际取消=" + cancelled);
        assertEquals(List.of("B"), ledger.liveSessions(),
                "B 必须仍被视为在途（A 的收尾无权动它），实际=" + ledger.liveSessions());

        // 进程退出档才批量取消在途
        f.flush(FlushScope.PROCESS_EXIT);
        assertEquals(List.of("B"), cancelled, "退出档应取消剩余在途 run，实际=" + cancelled);
    }

    // ---------- 业务数据落库（真 SQLite） ----------

    @Test
    void stop之后主库文件能独立读到最新数据() throws Exception {
        // 这条断的是 WAL 回放的实质：checkpoint 之后，<b>只拿主库文件</b>（不带 -wal）也能读到
        // 最后写进去的那行。原实现下主库可能停在旧快照，"拷走 db 取证"就会少最后几条 ——
        // 这正是"数据没落库"最常见的真实形态（数据其实在 -wal 里，只是没人搬）。
        Path db = dir.resolve("flush.db");
        SqliteSessionStore store = new SqliteSessionStore(db);
        store.create("s-copy", dir.toString(), "mock");
        store.appendEvent("s-copy", "unit", "{\"k\":1}");
        assertNotNull(store.checkpoint(FlushDefaults.NO_DEADLINE), "sqlite 实现必须覆盖默认 no-op");

        // 把主库单独拷走（不带 -wal/-shm），再开一个只读连接查最新那行
        Path copy = dir.resolve("copy-only-main.db");
        Files.copy(db, copy);
        try (SqliteSessionStore reopened = new SqliteSessionStore(copy)) {
            reopened.create("s-copy", dir.toString(), "mock");   // 独立库，需要建会话行才能挂事件
            String last = reopened.latestEventPayload("s-copy", "unit");
            assertNotNull(last, "只拿主库文件也必须读到最后一行（说明 WAL 已回放），实际=null");
            assertEquals(1, M.readTree(last).get("k").asInt());
        }
        store.close();
    }

    @Test
    void 退出记录落进event表且带日志尾部() throws Exception {
        Assemble.App app = Assemble.build(sqliteOpts("stop-report"));
        String sid = "stop-report";
        try {
            app.store().appendMessage(sid, dev.harnessj.schema.Message.user(
                    dev.harnessj.schema.Ids.next(), "看下退出记录"));
            app.engine().run(Ctx.background(), sid, "把这句话记下来");

            assertTrue(app.flusher().flush(FlushScope.PROCESS_EXIT), "收尾应真的跑一轮");

            List<String> rows = app.store().recentEventPayloads(
                    FlushDefaults.PROCESS_SCOPE, FlushDefaults.EV_PROCESS_EXIT, 10);
            assertEquals(1, rows.size(), "进程退出记录应恰好一条，实际=" + rows.size());
            JsonNode n = M.readTree(rows.get(0));
            assertEquals("process-exit", n.get("scope").asText(), "实际=" + n);
            assertTrue(n.get("pid").asLong() > 0, "要能指认是哪个进程，实际=" + n);
            assertTrue(n.has("steps"), "每步 status 必须在，实际=" + n);
            assertEquals("done", n.get("steps").get("timing-seal").get("status").asText(),
                    "报告之前的步骤应已带终态，实际=" + n.get("steps"));
            // 退出记录里<b>必然</b>看不到 store-checkpoint 的 status —— 它就是靠"先写记录、
            // 后 checkpoint"才能被回放进主库（记录晚于 checkpoint 就只能活在 -wal 里，
            // 拷主库取证会少这一行）。所以报告用 pending 字段如实声明"这几步在我之后才跑"。
            assertTrue(n.has("pending"), "报告必须声明尚未执行的步骤，实际=" + n);
            assertTrue(n.get("pending").toString().contains("store-checkpoint"),
                    "checkpoint 该出现在 pending 而不是被静默省略，实际=" + n.get("pending"));
            // 反过来：全跑完之后 lastReport 的 pending 必须为空（入口层拿到的是终态）
            assertTrue(app.flusher().lastReport().pending().isEmpty(),
                    "终态报告不该再有 pending，实际=" + app.flusher().lastReport().pending());
            // 日志尾部读数：停服后"最后停在哪一行"只在这份记录里（会话文件此时已被关掉）
            assertTrue(n.has("logTails"), "退出记录必须带日志尾部，实际=" + n);
        } finally {
            app.onClose().run();
        }
        // 收尾全跑完后，checkpoint 的留痕只能来自日志（库已关，读不到新行）——
        // 所以这里断 lastReport 的终态而不是再去查库。
        FlushCoordinator.Report rep = app.flusher().lastReport();
        assertEquals("done", rep.results().stream()
                        .filter(r -> r.name().equals("store-checkpoint")).findFirst().orElseThrow().status(),
                "checkpoint 必须真的跑成功，实际=" + rep.describe());
    }

    @Test
    void 两次stop只落一条退出记录() {
        // 真实退出路径上 flush 会被调两次（onClose 显式调 + shutdown hook 里那次），
        // 不做幂等就会写两条 —— 而排查时"哪条才是真收尾"是个没法回答的问题。
        Assemble.App app = Assemble.build(sqliteOpts("stop-dup"));
        try {
            assertTrue(app.flusher().flush(FlushScope.PROCESS_EXIT));
            assertFalse(app.flusher().flush(FlushScope.PROCESS_EXIT), "第二次必须被幂等挡住");
            // 断言必须在 onClose 之前写完：onClose 会真的关库（close 内部还要 checkpoint 一次），
            // 关完再查就是 "database connection closed" —— 那是测试自己的时序，不是被测行为。
            assertEquals(1, app.store().recentEventPayloads(
                            FlushDefaults.PROCESS_SCOPE, FlushDefaults.EV_PROCESS_EXIT, 10).size(),
                    "退出记录不得重复");
        } finally {
            app.onClose().run();     // 第三次 flush 尝试（同样被幂等挡住）
        }
    }

    @Test
    void 内存store下收尾不得报错() {
        // --mem 与 bench 用的就是 InMemorySessionStore：它没有"介质"可落，
        // checkpoint 必须走 SessionStore 的默认 no-op 而不是抛 UnsupportedOperation。
        Assemble.Options o = sqliteOpts("stop-mem");
        o.memoryOnly = true;
        Assemble.App app = Assemble.build(o);
        try {
            assertNull(app.store().checkpoint(FlushDefaults.NO_DEADLINE),
                    "内存实现应继承默认 no-op（返回 null＝无操作）");
            assertTrue(app.flusher().flush(FlushScope.PROCESS_EXIT));
            assertEquals(1, app.store().recentEventPayloads(
                    FlushDefaults.PROCESS_SCOPE, FlushDefaults.EV_PROCESS_EXIT, 10).size());
        } finally {
            app.onClose().run();
        }
    }

    @Test
    void run收尾每轮都跑不被退出幂等位挡死() {
        // TimingCollector 之外，run-end 还得真的挂上事件：serve 靠它维持"tail -f 实时"。
        Assemble.App app = Assemble.build(sqliteOpts("stop-runend"));
        String sid = "stop-runend";
        AtomicReference<String> seen = new AtomicReference<>();
        try {
            FlushCoordinator f = app.flusher();
            AtomicInteger runEnd = new AtomicInteger();
            // 探针步骤（不是"为测试开后门"：这正是入口层注册自定义收尾动作的公开能力，
            // IM 通道就是这么挂上去的）
            f.register(new FlushCoordinator.Step() {
                @Override
                public String name() {
                    return "probe-run-end";
                }

                @Override
                public void run(FlushScope scope, long deadlineMs, String session) {
                    if (scope == FlushScope.RUN_END) {
                        runEnd.incrementAndGet();
                        seen.set(session);
                    }
                }
            });
            app.engine().run(Ctx.background(), sid, "验证每轮收尾");
            assertEquals(1, runEnd.get(), "一轮 run 结束应触发一次 run-end 收尾，实际=" + runEnd.get());
            assertEquals(sid, seen.get(), "收尾必须带上是哪个会话，实际=" + seen.get());
        } finally {
            app.onClose().run();
        }
    }
}
