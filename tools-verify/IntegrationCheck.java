import dev.harnessj.context.SummaryCompactor;
import dev.harnessj.ctx.Ctx;
import dev.harnessj.engine.AgentEngine;
import dev.harnessj.engine.EngineConfig;
import dev.harnessj.eval.BenchmarkRunner;
import dev.harnessj.event.EventBus;
import dev.harnessj.event.Events;
import dev.harnessj.llm.HistoryFlattener;
import dev.harnessj.llm.MockLlmClient;
import dev.harnessj.llm.provider.ErrorClassifier;
import dev.harnessj.llm.LlmException;
import dev.harnessj.permission.*;
import dev.harnessj.schema.*;
import dev.harnessj.snapshot.ShadowGit;
import dev.harnessj.store.*;
import dev.harnessj.tool.*;
import dev.harnessj.tool.builtin.*;
import dev.harnessj.tool.mcp.McpClient;

import java.nio.file.*;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 13 项补齐功能的离线集成验证（联网 mvn test 后由 JUnit 接管同套断言）。
 */
public class IntegrationCheck {
    static int fail = 0;
    static ApprovalManager approvals7, approvals8;

    static void ok(boolean c, String m) {
        System.out.println((c ? "  PASS " : "  FAIL ") + m);
        if (!c) fail++;
    }

    public static void main(String[] a) throws Exception {
        Path tmp = Files.createTempDirectory("hic");

        // 1. SQLite 持久化 + 跨进程 resume 语义（重开连接即等价进程重启）
        Path db = tmp.resolve("h.db");
        try (var s1 = new SqliteSessionStore(db)) {
            s1.create("r", tmp.toString(), "mock");
            s1.appendMessage("r", Message.user("m1", "hello"));
            s1.appendMessage("r", Message.assistant("m2").withFinish(Message.FINISH_STOP, null));
        }
        try (var s2 = new SqliteSessionStore(db)) {
            ok(s2.messages("r").size() == 2, "SQLite 重开后会话完整（持久化优先）");
            ok(!s2.workingMemory("r").isEmpty(), "投影可读");
        }

        // 2. 中断孤儿合成（HistoryFlattener 三件套）
        Message assist = new Message("a1", Message.Role.ASSISTANT, null,
                List.of(new Part.ToolCallPart("c1", "bash", "{}", new Part.ToolState.Running(1))), null, null, false, 1);
        var flat = HistoryFlattener.normalize(List.of(assist));
        ok(flat.size() == 2 && flat.get(1).isObservation()
                && flat.get(1).text().contains("interrupted"), "pending/running 工具合成 interrupted 结果");

        // 3. prune 标记渲染
        Message marked = new Message("a2", Message.Role.ASSISTANT, null,
                List.of(new Part.ToolCallPart("c2", "bash", "{}", new Part.ToolState.Completed(1, 99L, "huge"))),
                null, null, false, 2);
        var flat2 = HistoryFlattener.normalize(List.of(marked, Message.observation("o2", "c2", "huge")));
        ok(flat2.stream().filter(Message::isObservation).anyMatch(m -> m.text().equals(HistoryFlattener.PRUNED)),
                "compactedAt 标记 → 读取侧替换占位");

        // 4. 错误分类
        ok(ErrorClassifier.classify(200, null, "This model's maximum context length is 8192 tokens")
                instanceof LlmException.ContextOverflowError, "溢出文本→ContextOverflowError");
        ok(ErrorClassifier.classify(429, null, "{}") instanceof LlmException.RateLimitedError, "429→RateLimited");
        ok(!(new dev.harnessj.llm.RetryPolicy(5, 500, 30000)).retryable(new LlmException.ContextOverflowError("x")),
                "溢出永不重试");

        // 5. MessageJson 全类型 round-trip
        Message rich = new Message("z", Message.Role.ASSISTANT, null,
                List.of(new Part.Text("hi", false), new Part.Reasoning("r", 1, 2),
                        new Part.ToolCallPart("c", "bash", "{}", new Part.ToolState.Completed(1, null, "out")),
                        new Part.StepFinish(new Message.Usage(1, 2, 0, 0, 0), "abc"),
                        new Part.CompactionTask(true, false, true, "t1")),
                new Message.Usage(3, 4, 5, 6, 7), "tool-calls", false, 9);
        ok(MessageJson.fromJson(MessageJson.toJson(rich)).parts().size() == 5, "JSON 编解码五类 part 无损");

        // 6. 压缩双轨（溢出→任务→LLM 摘要→投影重排）
        EventBus bus6 = new EventBus();
        SessionStore st6 = new InMemorySessionStore();
        st6.create("s6", tmp.toString(), "mock");
        MockLlmClient m6 = new MockLlmClient()
                .then(new LlmEvent.ToolCallReady("t1", "bash", "{\"command\":\"echo hi\"}"),
                        new LlmEvent.Finish(Message.FINISH_TOOL_CALLS, new Message.Usage(9000, 10, 0, 0, 0)))
                .then(new LlmEvent.TextStart(), new LlmEvent.TextDelta("SUMMARY-OK"), new LlmEvent.TextEnd(),
                        new LlmEvent.Finish(Message.FINISH_STOP, new Message.Usage(10, 5, 0, 0, 0)));
        var reg6 = baseReg(tmp);
        var llm6 = m6;
        EngineConfig cfg6 = new EngineConfig("mock", new ModelLimit(10_000, 0, 2_500), tmp, false, false, 0, 1000, false);
        var eng6 = new AgentEngine(llm6, reg6, st6, new DefaultPermissionEngine(RuleSet.yolo(), null, null),
                new ApprovalManager(bus6), bus6, cfg6, dev.harnessj.snapshot.SnapshotHook.noop(),
                new SummaryCompactor.Llm(llm6, st6, cfg6.limit(), "mock"));
        eng6.run(Ctx.background(), "s6", "任务");
        boolean hasMarker = st6.messages("s6").stream().anyMatch(m -> m.parts().stream()
                .anyMatch(p -> p instanceof Part.CompactionTask ct && ct.completed()));
        boolean hasSummary = st6.messages("s6").stream().anyMatch(m -> m.summary() && m.text().contains("SUMMARY-OK"));
        ok(hasMarker && hasSummary, "溢出触发 LLM 摘要压缩（双轨之一）");

        // 7. bash 拆链 + arity 记忆（一次 always 后同类不再弹）
        EventBus bus7 = new EventBus();
        SessionStore st7 = new InMemorySessionStore();
        st7.create("s7", tmp.toString(), "mock");
        AtomicInteger asked7 = new AtomicInteger();
        bus7.subscribe(Events.PermissionAsked.class, e -> {
            asked7.incrementAndGet();
            bus7.getClass(); // no-op
            new Thread(() -> {
                try {
                    Thread.sleep(30);
                } catch (Exception ignored) {
                }
            }).start();
            approvals7.resolve(e.requestId(), ApprovalManager.Reply.APPROVE_ALWAYS, null);
        });
        var ap7 = new ApprovalManager(bus7);
        approvals7 = ap7;
        var pm7 = new DefaultPermissionEngine(RuleSet.defaults(), st7.loadGrants(), st7::saveGrant);
        ap7.bindGrant(pm7);
        MockLlmClient m7 = new MockLlmClient()
                .then(new LlmEvent.ToolCallReady("r1", "bash", "{\"command\":\"rm /tmp/hic-nonexistent\"}"),
                        new LlmEvent.Finish(Message.FINISH_TOOL_CALLS, Message.Usage.ZERO))
                .then(new LlmEvent.ToolCallReady("r2", "bash", "{\"command\":\"rm -f x\"}"),
                        new LlmEvent.Finish(Message.FINISH_TOOL_CALLS, Message.Usage.ZERO))
                .then(new LlmEvent.Finish(Message.FINISH_STOP, Message.Usage.ZERO));
        var eng7 = new AgentEngine(m7, baseReg(tmp), st7, pm7, ap7, bus7,
                new EngineConfig("mock", new ModelLimit(200_000, 0, 8_000), tmp, false, false, 0, 5_000, false));
        eng7.run(Ctx.background(), "s7", "删两个文件");
        ok(asked7.get() == 1, "rm 首个弹审批、always 后 arity 记忆免弹（实际 asked=" + asked7.get() + "）");
        ok(st7.loadGrants().size() == 1 && st7.loadGrants().get(0)[1].startsWith("rm"),
                "grant 落库 pattern=" + (st7.loadGrants().isEmpty() ? "?" : st7.loadGrants().get(0)[1]));

        // 8a. 空转拦停：同参数+同输出触线 → 即时 DENY 回灌反思，不发审批、不等人（旧行为是 ASK）。
        EventBus bus8 = new EventBus();
        SessionStore st8 = new InMemorySessionStore();
        st8.create("s8", tmp.toString(), "mock");
        AtomicInteger doomAsked = new AtomicInteger();
        bus8.subscribe(Events.PermissionAsked.class, e -> {
            if (e.tool().equals("doom_loop")) doomAsked.incrementAndGet();
        });
        MockLlmClient m8 = new MockLlmClient();
        for (int i = 1; i <= 6; i++) {
            m8.then(new LlmEvent.ToolCallReady("d" + i, "bash", "{\"command\":\"sh /tmp/definitely-missing.sh\"}"),
                    new LlmEvent.Finish(Message.FINISH_TOOL_CALLS, Message.Usage.ZERO));
        }
        var eng8 = new AgentEngine(m8, baseReg(tmp), st8,
                new DefaultPermissionEngine(RuleSet.yolo(), null, null),
                new ApprovalManager(bus8), bus8,
                new EngineConfig("mock", new ModelLimit(200_000, 0, 8_000), tmp, false, false, 0, 5_000, true));
        var r8 = eng8.run(Ctx.background(), "s8", "重复失败");
        ok(doomAsked.get() == 0, "doom_loop 不再弹人工审批（实际 asked=" + doomAsked.get() + "）");
        ok(st8.loadGrants().isEmpty(), "拦停不写 grant（旧库白记 25 次 doom_loop）");
        // 前 3 次真执行（输出相同→计数 1/2/3），第 4 次触线拦停，第 5/6 次仍同参同输出继续拦，
        // 第 6 次达 DEF_DOOM_DENY_BUDGET=3 置 blocked 收轮。
        long denied8 = st8.messages("s8").stream().filter(mm -> mm.text().contains("ERR_DOOM_LOOP")).count();
        ok(denied8 >= 1, "拦停把证据回灌给了模型（观测到 " + denied8 + " 条 ERR_DOOM_LOOP）");
        ok(r8.stopReason().startsWith("blocked"), "超预算后终止本轮（" + r8.stopReason() + "）");

        // 8b. 误伤回归：同一动词、不同参数（正常探索）不得被拦——旧粗归一会把它们算成一伙。
        EventBus bus8b = new EventBus();
        SessionStore st8b = new InMemorySessionStore();
        st8b.create("s8b", tmp.toString(), "mock");
        MockLlmClient m8b = new MockLlmClient();
        String[] explore = {"grep -rn AAA a.txt", "grep -rn BBB b.txt", "grep -rn CCC c.txt",
                "grep -rn DDD d.txt", "grep -rn EEE e.txt"};
        for (int i = 0; i < explore.length; i++) {
            m8b.then(new LlmEvent.ToolCallReady("e" + i, "bash", "{\"command\":\"" + explore[i] + "\"}"),
                    new LlmEvent.Finish(Message.FINISH_TOOL_CALLS, Message.Usage.ZERO));
        }
        m8b.then(new LlmEvent.Finish(Message.FINISH_STOP, Message.Usage.ZERO));
        var eng8b = new AgentEngine(m8b, baseReg(tmp), st8b,
                new DefaultPermissionEngine(RuleSet.yolo(), null, null),
                new ApprovalManager(bus8b), bus8b,
                new EngineConfig("mock", new ModelLimit(200_000, 0, 8_000), tmp, false, false, 0, 5_000, true));
        var r8b = eng8b.run(Ctx.background(), "s8b", "逐个文件找不同关键词");
        long denied8b = st8b.messages("s8b").stream().filter(mm -> mm.text().contains("ERR_DOOM_LOOP")).count();
        ok(denied8b == 0, "5 条不同参数的 grep 未被拦（旧实现按动词归一，第 3 条即误伤）");
        ok(!r8b.stopReason().startsWith("blocked"), "探索型调用不被终止（" + r8b.stopReason() + "）");

        // 8c. 配置显式 ask 才恢复人工确认（缺省 deny 可被 harness.json 覆盖）。
        EventBus bus8c = new EventBus();
        SessionStore st8c = new InMemorySessionStore();
        st8c.create("s8c", tmp.toString(), "mock");
        AtomicInteger ask8c = new AtomicInteger();
        ApprovalManager ap8c = new ApprovalManager(bus8c);
        bus8c.subscribe(Events.PermissionAsked.class, e -> {
            if (e.tool().equals("doom_loop")) {
                ask8c.incrementAndGet();
                ap8c.resolve(e.requestId(), ApprovalManager.Reply.APPROVE_ONCE, null);
            }
        });
        RuleSet rs8c = RuleSet.yolo();
        rs8c.add(new Rule("doom_loop", "*", Rule.Action.ASK));
        var pm8c = new DefaultPermissionEngine(rs8c, null, null);
        ap8c.bindGrant(pm8c);
        MockLlmClient m8c = new MockLlmClient();
        for (int i = 1; i <= 6; i++) {
            m8c.then(new LlmEvent.ToolCallReady("a" + i, "bash", "{\"command\":\"sh /tmp/definitely-missing.sh\"}"),
                    new LlmEvent.Finish(Message.FINISH_TOOL_CALLS, Message.Usage.ZERO));
        }
        m8c.then(new LlmEvent.Finish(Message.FINISH_STOP, Message.Usage.ZERO));
        var eng8c = new AgentEngine(m8c, baseReg(tmp), st8c, pm8c, ap8c, bus8c,
                new EngineConfig("mock", new ModelLimit(200_000, 0, 8_000), tmp, false, false, 0, 5_000, true));
        eng8c.run(Ctx.background(), "s8c", "重复失败但要求人工确认");
        ok(ask8c.get() >= 1, "配置 doom_loop=ask 时才弹人工确认（实际 asked=" + ask8c.get() + "）");

        // 9. question 挂起-唤醒
        EventBus bus9 = new EventBus();
        var qm9 = new QuestionManager(bus9);
        bus9.subscribe(Events.QuestionAsked.class, e -> qm9.resolve(e.requestId(), List.of("方案A")));
        SessionStore st9 = new InMemorySessionStore();
        st9.create("s9", tmp.toString(), "mock");
        var reg9 = baseReg(tmp);
        reg9.register(new QuestionTool((id, sid, qs) -> qm9.ask(Ctx.background(), id, sid, qs, 5_000)));
        MockLlmClient m9 = new MockLlmClient()
                .then(new LlmEvent.ToolCallReady("q1", "question", "{\"questions\":[{\"question\":\"选哪个\"}]}"),
                        new LlmEvent.Finish(Message.FINISH_TOOL_CALLS, Message.Usage.ZERO))
                .then(new LlmEvent.Finish(Message.FINISH_STOP, Message.Usage.ZERO));
        new AgentEngine(m9, reg9, st9, new DefaultPermissionEngine(RuleSet.yolo(), null, null),
                new ApprovalManager(bus9), bus9,
                new EngineConfig("mock", new ModelLimit(200_000, 0, 8_000), tmp, false, false, 0, 5_000, false))
                .run(Ctx.background(), "s9", "问一下");
        ok(st9.messages("s9").stream().anyMatch(m -> m.isObservation() && m.text().contains("方案A")),
                "question 工具挂起-唤醒回灌答案");

        // 9b. 多题必须答齐才唤醒（防"点一题就跑"回归）
        EventBus bus9b = new EventBus();
        var qm9b = new QuestionManager(bus9b);
        String threeQs = "[{\"question\":\"选A?\"},{\"question\":\"选B?\"},{\"question\":\"选C?\"}]";
        var got9b = new java.util.concurrent.atomic.AtomicReference<List<String>>();
        var woke9b = new java.util.concurrent.atomic.AtomicBoolean();
        Thread asker = new Thread(() -> {
            try {
                got9b.set(qm9b.ask(Ctx.background(), "rq1", "s9b", threeQs, 5_000));
                woke9b.set(true);
            } catch (InterruptedException bad) {
                got9b.set(List.of("interrupted"));
            }
        });
        asker.start();
        Thread.sleep(200);
        boolean first = qm9b.resolve("rq1", List.of("甲"));                 // 只答第 1 题
        Thread.sleep(200);
        boolean second = qm9b.resolve("rq1", List.of("", "乙"));            // 补第 2 题（按题序对齐）
        Thread.sleep(200);
        ok(!first && !second && !woke9b.get(), "多题只答部分时不唤醒引擎线程");
        ok(qm9b.remaining("rq1") == 1, "remaining 正确反映还差 1 题（实测 " + qm9b.remaining("rq1") + "）");
        ok(qm9b.snapshot("s9b").size() == 1 && qm9b.snapshot("s9b").get(0).answered() == 2,
                "snapshot 可重放挂起提问与作答进度");
        boolean third = qm9b.resolve("rq1", List.of("", "", "丙"));         // 答完最后一题
        asker.join(3_000);
        ok(third && woke9b.get() && List.of("甲", "乙", "丙").equals(got9b.get()),
                "答齐全部问题才唤醒且按题序回灌（" + got9b.get() + "）");

        // 9c. 顺序补位（CLI /answer 一次一条）+ 空 questions 兜底为 1 题
        var qm9c = new QuestionManager(new EventBus());
        var woke9c = new java.util.concurrent.atomic.AtomicBoolean();
        var got9c = new java.util.concurrent.atomic.AtomicReference<List<String>>();
        Thread askerC = new Thread(() -> {
            try {
                got9c.set(qm9c.ask(Ctx.background(), "rq2", "s9c", "[]", 5_000));
                woke9c.set(true);
            } catch (InterruptedException bad) {
                got9c.set(List.of("interrupted"));
            }
        });
        askerC.start();
        Thread.sleep(200);
        boolean c1 = qm9c.answerNext("rq2", "唯一答案");
        askerC.join(3_000);
        ok(c1 && woke9c.get() && got9c.get().size() == 1 && "唯一答案".equals(got9c.get().get(0)),
                "空 questions 兜底 1 题，answerNext 顺序补位即唤醒并回灌（" + got9c.get() + "）");

        // 10. snapshot track + revert（撤销最后一轮）
        Path repo = Files.createTempDirectory("snap");
        ShadowGit git = new ShadowGit(repo, tmp.resolve("snapdata"));
        if (git.available()) {
            EventBus bus10 = new EventBus();
            SessionStore st10 = new InMemorySessionStore();
            st10.create("s10", repo.toString(), "mock");
            MockLlmClient m10 = new MockLlmClient()
                    .then(new LlmEvent.ToolCallReady("w1", "bash", "{\"command\":\"echo hi > f.txt\"}"),
                            new LlmEvent.Finish(Message.FINISH_TOOL_CALLS, Message.Usage.ZERO))
                    .then(new LlmEvent.Finish(Message.FINISH_STOP, Message.Usage.ZERO));
            new AgentEngine(m10, baseReg(repo), st10, new DefaultPermissionEngine(RuleSet.yolo(), null, null),
                    new ApprovalManager(bus10), bus10,
                    new EngineConfig("mock", new ModelLimit(200_000, 0, 8_000), repo, false, false, 0, 5_000, false),
                    git, null).run(Ctx.background(), "s10", "写文件");
            boolean existed = Files.exists(repo.resolve("f.txt"));
            String h0 = st10.messages("s10").stream().flatMap(m -> m.parts().stream())
                    .filter(p -> p instanceof Part.StepFinish).map(p -> ((Part.StepFinish) p).snapshotHash())
                    .filter(java.util.Objects::nonNull).findFirst().orElse(null);
            // 白名单传 null = 整仓撤销（等价 CLI 显式 revert 全部差异）。
            // 这里必须 null：f.txt 是 bash 重定向建的，TouchedFiles 只认 edit/write 的 path，
            // 按设计 bash 产物不进白名单（宁少动不误删），用空集会被判为"无可撤销内容"。
            dev.harnessj.snapshot.SnapshotHook.RevertResult rr = git.revert("s10", h0, null);
            ok(existed && h0 != null && rr.done() && !Files.exists(repo.resolve("f.txt")),
                    "影子 git 快照 + revert 撤销文件（existed=" + existed + " done=" + rr.done()
                            + " deleted=" + rr.deleted() + "）");
        } else {
            ok(false, "snapshot：git 不可用");
        }

        // 11. eval 基准（Fail-to-Pass 管线离线验证）
        var results = BenchmarkRunner.run(BenchmarkRunner.builtinCases(), (sandbox, turns) -> (sessionId, prompt) -> {
            EventBus b = new EventBus();
            SessionStore st = new InMemorySessionStore();
            st.create(sessionId, sandbox.toString(), "mock");
            String path = prompt.contains("NOTES") ? "NOTES.md" : "config.txt";
            String content = prompt.contains("NOTES") ? "# NOTES\\nTODO: implement\\n" : "line1\\n  v = \\\"2.0.0\\\"\\nline3\\n";
            MockLlmClient m = new MockLlmClient().then(
                            new LlmEvent.ToolCallReady("b1", "write_file", "{\"path\":\"" + path + "\",\"content\":\"" + content + "\"}"),
                            new LlmEvent.Finish(Message.FINISH_TOOL_CALLS, Message.Usage.ZERO))
                    .then(new LlmEvent.Finish(Message.FINISH_STOP, Message.Usage.ZERO));
            new AgentEngine(m, baseReg(sandbox), st, new DefaultPermissionEngine(RuleSet.yolo(), null, null),
                    new ApprovalManager(b), b,
                    new EngineConfig("mock", new ModelLimit(200_000, 0, 8_000), sandbox, false, false,
                            turns > 0 ? turns : 8, 5_000, false)).run(Ctx.background(), sessionId, prompt);
            return 0d;
        });
        ok(results.stream().allMatch(BenchmarkRunner.TestResult::passed), "Benchmark 全部通过\n"
                + BenchmarkRunner.report(results));

        // 12. MCP 命名净化 + ShellParser 拆链 + 溢出正则等单元点
        ok(McpClient.sanitize("server a/b").equals("server_a_b"), "MCP 命名净化");
        ok(ShellParser.split("git add . && rm -f x | grep y").size() == 3, "bash 拆链 3 段");
        ok(ArityTable.prefix("git checkout main").equals("git checkout *"), "arity 前缀 git checkout *");

        System.out.println(fail == 0 ? "\nALL INTEGRATION PASS" : "\n" + fail + " FAILED");
        System.exit(fail == 0 ? 0 : 1);
    }

    static ToolRegistry baseReg(Path dir) throws Exception {
        ToolRegistry r = new ToolRegistry(new Truncate(dir.resolve(".harness")));
        r.register(new ReadTool());
        r.register(new WriteTool());
        r.register(new EditTool());
        r.register(new BashTool());
        r.register(new TodoTool(new dev.harnessj.tool.gateway.TodoSink() {
            public void save(String s, String j) {
            }

            public String load(String s) {
                return "[]";
            }
        }));
        return r;
    }
}
