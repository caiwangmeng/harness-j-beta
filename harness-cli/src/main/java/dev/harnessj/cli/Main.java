package dev.harnessj.cli;

import dev.harnessj.common.CliDefaults;
import dev.harnessj.ctx.Ctx;
import dev.harnessj.eval.BenchmarkRunner;
import dev.harnessj.schema.Ids;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.Part;
import dev.harnessj.store.Session;
import dev.harnessj.store.SessionStore;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * harness-j 入口。子命令：run(默认) | serve | bench | revert | sessions | deps。
 * 审批/提问不阻塞输入：引擎跑在虚拟线程，主线程泵 stdin（/approve /reject /answer）。[JC F-22/18][OC cli]
 */
public final class Main {

    public static void main(String[] args) throws Exception {
        // 全局开关先落：级别必须早于第一次 Logs.get（绑定后 logger 会快照实现）。
        String lv = optValue(args, "--log-level");
        if (lv != null) dev.harnessj.log.Logs.setLevelSpec(lv);
        String mode = args.length > 0 && (args[0].equals("serve") || args[0].equals("bench")
                || args[0].equals("revert") || args[0].equals("sessions")
                || args[0].equals("delete") || args[0].equals("deps")) ? args[0] : "run";
        Path logFile = RunLog.install(mode); // 运行日志 → <tmpdir>/harness/logs
        if (logFile != null) System.err.println("[runlog] " + logFile);
        if (args.length > 0) {
            switch (args[0]) {
                case "serve" -> {
                    ServeCommand.main(slice(args));
                    return;
                }
                case "bench" -> {
                    bench(parse(slice(args)));
                    return;
                }
                case "revert" -> {
                    revert(parse(slice(args)));
                    return;
                }
                case "sessions" -> {
                    sessions(parse(slice(args)));
                    return;
                }
                case "delete" -> {
                    deleteSession(parse(slice(args)));
                    return;
                }
                case "compact" -> {
                    compact(parse(slice(args)));
                    return;
                }
                case "deps" -> {
                    DepsCommand.main(slice(args));
                    return;
                }
                default -> {
                }
            }
        }
        Opts o = parse(args);
        Assemble.App app;
        try {
            app = Assemble.build(o.toAssemble());
        } catch (IllegalStateException cfg) {
            System.err.println("配置错误: " + cfg.getMessage());
            System.err.println("提示: 检查 " + CliDefaults.DEF_CONFIG_FILE + "（-c 可指定路径），或 harness --help");
            System.exit(2);
            return;
        }
        if (o.prompt != null) {
            runPumped(app, o.prompt, o);
        } else {
            repl(app, o);
        }
        app.onClose().run();
    }

    private static Opts parse(String[] args) {
        String prompt = null, session = null, model = null, provider = CliDefaults.DEF_PROVIDER, config = null;
        Path dir = null;
        boolean thinking = false, plan = false, yolo = true, mem = false, noSnap = false;
        int turns = 0;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "run" -> {
                }
                case "-p", "--prompt" -> prompt = args[++i];
                case "-d", "--dir" -> dir = Path.of(args[++i]);
                case "-s", "--session" -> session = args[++i];
                case "--model" -> model = args[++i];
                case "--provider" -> provider = args[++i];
                case "-c", "--config" -> config = args[++i];
                case "--turns" -> turns = Integer.parseInt(args[++i]);
                case "--thinking" -> thinking = true;
                case "--plan" -> plan = true;
                case "--no-yolo" -> yolo = false;
                case "--mem" -> mem = true;
                case "--no-snapshot" -> noSnap = true;
                case "-h", "--help" -> {
                    help();
                    System.exit(0);
                }
                default -> {
                    if (!a.startsWith("-") && prompt == null) prompt = a;
                }
            }
        }
        return new Opts(prompt, session, dir, thinking, plan, yolo, turns, provider, model, config, mem, noSnap);
    }

    /**
     * headless 执行 + stdin 泵（审批口令即使在管道里也安全）。
     */
    private static void runPumped(Assemble.App app, String prompt, Opts o) throws Exception {
        String sid = sessionId(app, o);
        RunLog.adoptSession(sid); // CLI 单会话：把启动文件并入 harness-<sid>.log
        dev.harnessj.ctx.Ctx rootCtx = dev.harnessj.ctx.Span.start(Ctx.background(), "CLI.Root");
        dev.harnessj.ctx.Span root = rootCtx.get(dev.harnessj.ctx.Ctx.SPAN_KEY, dev.harnessj.ctx.Span.class);
        AtomicBoolean done = new AtomicBoolean();
        CountDownLatch latch = new CountDownLatch(1);
        // 线程名进日志 [%t] 位与 jstack：虚拟线程不命名就是空白，多会话并发时无法归因。
        Thread.ofVirtual().name("h-run-" + sid).start(() -> {
            try {
                app.engine().run(rootCtx, sid, prompt);
            } catch (Exception e) {
                System.err.println("运行失败: " + e);
            } finally {
                if (root != null) root.end();
                exportTrace(app, root, sid);
                done.set(true);
                latch.countDown();
            }
        });
        pumpStdin(app, done, null, sid);
        latch.await();
    }

    private static void repl(Assemble.App app, Opts o) throws Exception {
        System.out.println("harness-j REPL — 多轮持久会话；运行中直接输入即注入(下一轮转向)；"
                + "/stop 中断 | /approve|/reject <id> | /answer <id> <ans> | /sessions | /compact | /exit");
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String sid = sessionId(app, o);
        RunLog.adoptSession(sid); // CLI 单会话：把启动文件并入 harness-<sid>.log
        AtomicBoolean running = new AtomicBoolean();
        Ctx[] current = {null};
        // Ctrl+C：运行中→取消当前任务(状态安全落库可续)；空闲→退出。
        try {
            sun.misc.Signal.handle(new sun.misc.Signal("INT"), sig -> {
                if (running.get() && current[0] != null) {
                    current[0].cancel("user-interrupt");
                    System.out.println("\n(已发送中断，当前轮收尾中…再按 Ctrl+C 或输入 /exit 退出)");
                } else {
                    System.out.println("\nbye");
                    System.exit(0);
                }
            });
        } catch (Throwable noSignal) { /* 部分平台不支持，退回 /stop */ }

        while (true) {
            System.out.print(running.get() ? "harness[运行中·可注入]> " : "harness> ");
            System.out.flush();
            String line = in.readLine();
            if (line == null) break;
            line = line.trim();
            if (line.isEmpty()) continue;
            if (line.equals("/exit") || line.equals("/quit")) break;
            if (line.equals("/stop")) {
                if (current[0] != null && running.get()) {
                    current[0].cancel("user-stop");
                    System.out.println("(已中断，任务状态已落库——输入内容可继续)");
                }
                continue;
            }
            if (line.equals("/sessions")) {
                printSessions(app.store());
                continue;
            }
            if (line.equals("/compact")) {
                if (running.get()) {
                    System.out.println("(引擎运行中，先 /stop 再压缩)");
                    continue;
                }
                compactNow(app, sid);
                continue;
            }
            if (handleCommand(app, line)) continue;

            if (running.get()) {
                // 运行中注入：直接落库为 user 消息，引擎每轮重载投影，下一轮即可看到并转向。
                app.store().appendMessage(sid, dev.harnessj.schema.Message.user(dev.harnessj.schema.Ids.next(), line));
                System.out.println("(已注入，引擎下一轮响应)");
                continue;
            }
            startRun(app, sid, line, running, current);
        }
        // stdin EOF：等待在途任务收尾后再退出（管道场景不丢消息）。
        while (running.get()) Thread.sleep(CliDefaults.DEF_STDIN_POLL_MS);
    }

    private static void startRun(Assemble.App app, String sid, String input,
                                 AtomicBoolean running, Ctx[] current) {
        running.set(true);
        Ctx rootCtx = dev.harnessj.ctx.Span.start(Ctx.background(), "CLI.Root");
        current[0] = rootCtx;
        dev.harnessj.ctx.Span root = rootCtx.get(dev.harnessj.ctx.Ctx.SPAN_KEY, dev.harnessj.ctx.Span.class);
        Thread.ofVirtual().name("h-run-" + sid).start(() -> {
            try {
                app.engine().run(rootCtx, sid, input);
            } catch (Exception e) {
                System.err.println("运行失败: " + e);
            } finally {
                if (root != null) root.end();
                exportTrace(app, root, sid);
                current[0] = null;
                running.set(false);
                // 竞态兜底：注入恰发生在引擎出口检查之后 → 自动续跑消费之。
                if (hasUnanswered(app.store(), sid)) {
                    startRun(app, sid, null, running, current);
                }
            }
        });
    }

    /**
     * 最后一条非 observation 的 user 是否新于最后一条 assistant。
     */
    private static boolean hasUnanswered(dev.harnessj.store.SessionStore store, String sid) {
        String lastUser = null, lastAssistant = null;
        for (var m : store.messages(sid)) {
            if (m.role() == dev.harnessj.schema.Message.Role.USER && !m.isObservation()) lastUser = m.id();
            if (m.role() == dev.harnessj.schema.Message.Role.ASSISTANT) lastAssistant = m.id();
        }
        return lastUser != null && (lastAssistant == null || lastUser.compareTo(lastAssistant) > 0);
    }

    /**
     * 运行期间读取命令行（headless 用独立线程泵）；普通行注入会话实现运行中转向。
     */
    private static void pumpStdin(Assemble.App app, AtomicBoolean done, BufferedReader in, String sid) throws Exception {
        BufferedReader r = in != null ? in : new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line;
        while (!done.get()) {
            if (!r.ready()) {
                Thread.sleep(CliDefaults.DEF_PUMP_POLL_MS);
                continue;
            }
            if ((line = r.readLine()) == null) {
                break;
            }
            if (!line.isBlank() && !handleCommand(app, line.trim())) {
                app.store().appendMessage(sid, dev.harnessj.schema.Message.user(
                        dev.harnessj.schema.Ids.next(), line.trim()));
                System.out.println("(已注入，引擎下一轮响应)");
            }
        }
    }

    private static boolean handleCommand(Assemble.App app, String line) {
        if (line.startsWith("/approve ")) {
            String[] f = line.split("\\s+");
            app.approvals().resolve(f[1],
                    f.length > 2 && f[2].equals("always")
                            ? dev.harnessj.permission.ApprovalManager.Reply.APPROVE_ALWAYS
                            : dev.harnessj.permission.ApprovalManager.Reply.APPROVE_ONCE,
                    null);
            return true;
        }
        if (line.startsWith("/reject ")) {
            app.approvals().resolve(line.split("\\s+")[1],
                    dev.harnessj.permission.ApprovalManager.Reply.REJECT, null);
            return true;
        }
        if (line.startsWith("/answer ")) {
            // 一次提问可含 N 题：这里按"顺序补位"填入下一个未答槽位，答完最后一题才唤醒引擎。
            // 旧实现一次 resolve 就 complete，等于用户答第 1 题任务就开跑了。
            String[] f = line.split("\\s+", 3);
            String id = f[1];
            boolean done = app.questions().answerNext(id, f.length > 2 ? f[2] : "");
            int left = app.questions().remaining(id);
            System.out.println(done ? "[answer] 已收齐，继续执行"
                    : left > 0 ? "[answer] 已记录，还剩 " + left + " 题：/answer " + id + " <答案>"
                    : "[answer] 该提问已结束（超时/取消）");
            return true;
        }
        return false;
    }

    private static void bench(Opts o) {
        Assemble.Options ao = o.toAssemble();
        BenchmarkRunner.EngineFactory factory = (sandbox, turns) -> (sessionId, prompt) -> {
            Assemble.Options bo = new Assemble.Options();
            bo.dir = sandbox;
            bo.session = sessionId;
            bo.turns = turns > 0 ? turns : CliDefaults.DEF_BENCH_TURNS;
            bo.memoryOnly = true;
            bo.noSnapshot = true;
            bo.yolo = true;
            bo.scriptedClient = o.provider.equals("mock") || o.provider.equals("auto")
                    ? benchScript(prompt) : null;
            bo.provider = bo.scriptedClient != null ? "mock" : o.provider;
            Assemble.App app = Assemble.build(bo);
            try {
                app.engine().run(Ctx.background(), sessionId, prompt);
                return app.store().session(sessionId).map(Session::totalCost).orElse(0d);
            } finally {
                app.onClose().run();
            }
        };
        long t0 = System.currentTimeMillis();
        var results = BenchmarkRunner.run(BenchmarkRunner.builtinCases(), factory);
        System.out.print(BenchmarkRunner.report(results));
        System.out.println("总耗时 " + (System.currentTimeMillis() - t0) + "ms");
    }

    /**
     * 离线基准的确定性 agent 脚本（联网带 key 时 bench 走真实模型）。
     */
    private static dev.harnessj.llm.MockLlmClient benchScript(String prompt) {
        String path = prompt.contains("NOTES") ? "NOTES.md" : "config.txt";
        String content = prompt.contains("NOTES") ? "# NOTES\nTODO: implement\n" : "line1\n  v = \"2.0.0\"\nline3\n";
        return new dev.harnessj.llm.MockLlmClient()
                .then(new dev.harnessj.schema.LlmEvent.ToolCallReady("b1", "write_file",
                                "{\"path\":\"" + path + "\",\"content\":" + quote(content) + "}"),
                        new dev.harnessj.schema.LlmEvent.Finish(Message.FINISH_TOOL_CALLS, new Message.Usage(10, 5, 0, 0, 0)))
                .then(new dev.harnessj.schema.LlmEvent.Finish(Message.FINISH_STOP, new Message.Usage(10, 3, 0, 0, 0)));
    }

    private static String quote(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\n", "\\n").replace("\"", "\\\"") + "\"";
    }

    private static void revert(Opts o) {
        Assemble.Options ao = o.toAssemble();
        ao.yolo = true;
        Assemble.App app = Assemble.build(ao);
        try {
            String sid = sessionId(app, o);
            List<String> hashes = new ArrayList<>();
            for (Message m : app.store().messages(sid)) {
                for (Part p : m.parts()) {
                    if (p instanceof Part.StepFinish sf && sf.snapshotHash() != null) hashes.add(sf.snapshotHash());
                }
            }
            if (hashes.isEmpty()) {
                System.out.println("该会话没有快照记录（可能 --no-snapshot 或无 git）");
                return;
            }
            String to = hashes.get(hashes.size() - 1); // 最后一轮开始前的状态 = 撤销最后一轮
            app.snapshots().revert(to);
            System.out.println("已撤销到 " + to.substring(0, Math.min(8, to.length())) + "（最后一轮之前的工作区状态）");
        } finally {
            app.onClose().run();
        }
    }

    private static void sessions(Opts o) {
        Assemble.Options ao = o.toAssemble();
        Assemble.App app = Assemble.build(ao);
        try {
            printSessions(app.store());
        } finally {
            app.onClose().run();
        }
    }

    /**
     * harness compact [-s session] —— 立即跑一次 LLM 语义摘要压缩（compaction.auto=false 时的手动入口）。
     */
    private static void compact(Opts o) {
        Assemble.App app = Assemble.build(o.toAssemble());
        try {
            compactNow(app, sessionId(app, o));
        } finally {
            app.onClose().run();
        }
    }

    private static void compactNow(Assemble.App app, String sid) {
        try {
            app.engine().compactNow(dev.harnessj.ctx.Ctx.background(), sid);
            System.out.println("已压缩会话 " + sid + "（摘要落库，投影自此只带 summary + tail）");
        } catch (Exception e) {
            System.err.println("压缩失败: " + e.getMessage());
        }
    }

    /**
     * harness delete -s <session> —— 删会话（消息/事件/任务/待办一并清除，不可恢复）。
     */
    private static void deleteSession(Opts o) {
        if (o.session == null) {
            System.err.println("用法: harness delete -s <session>   （先 harness sessions 看列表）");
            return;
        }
        Assemble.App app = Assemble.build(o.toAssemble());
        try {
            System.out.println(app.store().deleteSession(o.session)
                    ? "已删除会话 " + o.session : "会话不存在 " + o.session);
        } finally {
            app.onClose().run();
        }
    }

    private static void printSessions(SessionStore store) {
        for (Session s : store.listSessions()) {
            System.out.printf("%-28s %-40s turns=%-4d in=%-8d cache=%d/%d out=%-6d hit=%.0f%% updated=%s%n",
                    s.id(), s.workDir(), s.turns(), s.inputTokens(), s.cacheRead(), s.cacheWrite(),
                    s.outputTokens(), Math.max(0, s.cacheHitRate()), s.updatedAt());
        }
    }

    private static String sessionId(Assemble.App app, Opts o) {
        if (o.session != null) return o.session;
        return app.store().listSessions().stream().findFirst().map(Session::id).orElse(CliDefaults.DEF_SESSION_ID_PREFIX + Ids.next());
    }

    private static void exportTrace(Assemble.App app, dev.harnessj.ctx.Span root, String sid) {
        if (root == null) return;
        try {
            Path f = dev.harnessj.observability.Tracer.export(root, app.dataDir(), sid);
            System.out.println("[trace] " + f);
        } catch (Exception ignore) {
        }
    }

    /** 取 {@code --flag value} 形式的值（不存在返回 null）。 */
    private static String optValue(String[] args, String flag) {
        for (int i = 0; i + 1 < args.length; i++) {
            if (args[i].equals(flag)) return args[i + 1];
        }
        return null;
    }

    private static String[] slice(String[] args) {
        return java.util.Arrays.copyOfRange(args, 1, args.length);
    }

    private static void help() {
        System.out.println("""
                harness [run] -p "<指令>" [-d dir] [-s session] [--thinking] [--plan] [--turns N]
                        [--no-yolo] [--model provider/model] [--provider <id>|openai|anthropic|mock]
                        [-c harness.json] [--mem] [--no-snapshot]
                  harness -d <dir>           # 交互 REPL：多轮持久会话；运行中输入=注入转向；/stop 或 Ctrl+C 中断
                  harness serve [port] [webDir] [--dir <工作区>]   # HTTP + SSE (默认 48080)
                        # 工作区＝新建会话的默认目录 + .harness 数据目录所在处；
                        # 缺省 $HARNESS_WORK_DIR（别名 HARNESS_WORKSPACE），再缺省才回落 cwd。
                        # bin/harness-j 总会显式传 --dir，别依赖启动时的 pwd。
                  harness bench              # 基准跑分（离线用确定性脚本，带 key 走真模型）
                  harness revert -s <sid>    # git 影子快照撤销最后一轮
                  harness sessions
                  harness compact [-s sid]  # 手动跑一次摘要压缩（REPL 内 /compact 同义）
                  harness delete -s <sid>    # 删除会话（消息/事件/任务/待办一并清除，不可恢复）
                  harness deps               # 除 JDK 外的第三方 jar/sdk 清单 + 日志实现绑定
                日志（门面 dev.harnessj.log，实现 log4j2 可换）：
                        --log-level "info,dev.harnessj.context=debug"（等价环境变量 HARNESS_LOG）；
                        HARNESS_LOG_PROVIDER=simple|none|log4j2 换实现；-Dharness.log.file=<path> 另落滚动文件；
                        HARNESS_LOG_CONFIG=<path> 自带 log4j2 配置。
                模型配置：harness.json（opencode 全局 JSON 风格：provider/models/model/small_model），
                        合并链 ~/.harness/config/{config,harness}.json → $HARNESS_CONFIG（排他）→
                        cwd 向上至 git root 每级 harness.json|harness.jsonc|.harness/|config/ →
                        $HARNESS_CONFIG_CONTENT；字符串支持 {env:VAR}/{file:path}；mcp 段暂不支持。
                        无 harness.json 时：provider=auto 检测到 *_API_KEY 用真实模型，否则内置 mock 演示。""");
    }

    private record Opts(String prompt, String session, java.nio.file.Path dir, boolean thinking, boolean plan,
                        boolean yolo, int turns, String provider, String model, String config,
                        boolean mem, boolean noSnapshot) {
        Assemble.Options toAssemble() {
            Assemble.Options a = new Assemble.Options();
            a.dir = dir;
            a.session = session;
            a.thinking = thinking;
            a.plan = plan;
            a.yolo = yolo;
            a.turns = turns;
            a.provider = provider;
            a.config = config;
            a.memoryOnly = mem;
            a.noSnapshot = noSnapshot;
            if (model != null) {
                a.model = model;
                a.modelSet = true;
            }
            return a;
        }
    }
}
