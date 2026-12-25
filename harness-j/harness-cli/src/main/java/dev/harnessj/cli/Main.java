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
        // 启动校验·阶段一：只依赖 DEF_* 编译期常量，必须在任何引擎循环（run/serve/bench）之前跑。
        // 为什么不能只靠单测：bin/harness-j.sh 重打包打的是 -DskipTests，测试对线上启动零保护。
        StartupGuards.checkConstantsOrDie();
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
        recycleEmptySession(app, o.session);
        app.onClose().run();
    }

    private static Opts parse(String[] args) {
        String prompt = null, session = null, model = null, provider = CliDefaults.DEF_PROVIDER, config = null;
        Path dir = null;
        boolean thinking = false, plan = false, yolo = true, mem = false, noSnap = false;
        boolean all = false;   // revert --all：不受"本会话写过"白名单限制，整仓回滚
        int steps = 0;         // revert --steps N / --steps last：回滚到第 N 个检查点
        int turns = 0;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "run" -> {
                }
                case "--all" -> all = true;
                case "--steps" -> {
                    String v = i + 1 < args.length ? args[++i] : "last";
                    if ("last".equals(v) || v.isBlank()) steps = 1;
                    else if (v.matches("\\d+")) steps = Integer.parseInt(v);
                    else {
                        System.err.println("--steps 需要数字或 last，收到: " + v);
                        System.exit(2);
                    }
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
        return new Opts(prompt, session, dir, thinking, plan, yolo, turns, provider, model, config, mem, noSnap,
                all, steps);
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
                + "/stop 中断 | /approve|/reject <id> | /answer <id> <ans> | /sessions | /compact | /revert [N] [all] | /exit");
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
            // 回滚：与 `harness revert` 同一实现（doRevert），避免两处漂移。
            // 用法 /revert [N] [all] —— N=撤销最近 N 轮，all=整仓回滚（含 bash 产物）。
            if (line.equals("/revert") || line.startsWith("/revert ")) {
                if (running.get()) {
                    System.out.println("(引擎运行中，先 /stop 再回滚——否则会与正在写的文件抢)");
                    continue;
                }
                int rSteps = 1;
                boolean rAll = false;
                boolean bad = false;
                for (String tok : line.substring("/revert".length()).trim().split("\\s+")) {
                    if (tok.isEmpty() || tok.equals("last")) continue;
                    if (tok.equals("all")) {
                        rAll = true;
                    } else if (tok.matches("\\d+")) {
                        rSteps = Integer.parseInt(tok);
                    } else {
                        bad = true;
                    }
                }
                if (bad) {
                    System.out.println("用法: /revert [轮数N] [all]   例: /revert 2  或  /revert all");
                    continue;
                }
                if (doRevert(app, sid, rSteps, rAll)) {
                    System.out.println("(工作区文件已改变，后续对话基于旧内容——建议重新给出指令)");
                }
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

    /**
     * 回滚主体。CLI 子命令与 REPL 的 /revert 共用——两份实现必然漂移（尤其错误分支），
     * 所以只留这一处。不含 app.onClose()：REPL 的 app 是长活的，收尾归调用方。
     *
     * @param steps 撤销最近 N 轮（&lt;1 按 1）
     * @param all   true=不设本会话白名单，整仓回滚
     * @return 是否真的动了文件（供 REPL 判断该不该提示"可继续"）
     */
    private static boolean doRevert(Assemble.App app, String sid, int steps, boolean all) {
        List<String> hashes = dev.harnessj.snapshot.TouchedFiles.checkpoints(app.store().messages(sid));
        if (hashes.isEmpty()) {
            System.out.println("该会话没有快照记录（可能 --no-snapshot 或无 git）");
            return false;
        }
        // hashes[i] = 第 i 轮的「轮前状态」。撤销最后 N 轮 ⇒ 回到 hashes[size-N]。
        // 注意这不是"第 N 个文件版本"：mock/无工具的轮次也会产生检查点，
        // 所以只改了 1 个文件的会话可能要 steps=2 才回到写入前（实测 e2e 撞过）。
        // 越界就钳到最早一档，而不是报错——用户要的是"回到干净状态"。
        int back = Math.max(1, steps);
        int idx = Math.max(0, hashes.size() - back);
        if (back > hashes.size()) {
            System.out.println("该会话只有 " + hashes.size() + " 个检查点，回滚到最早一档");
        }
        String to = hashes.get(idx);
        // "null" 字面量要挡：早期落库把 null 目录写成字符串 "null"，
        // Path.of("null") 是相对路径，会让白名单全 miss → revert 误报"无内容可撤销"
        Path wd = app.store().session(sid).map(dev.harnessj.store.Session::workDir)
                .filter(w -> w != null && !w.isBlank() && !"null".equals(w))
                .map(Path::of).orElse(Assemble.defaultWorkDir());
        // 白名单=本会话真正写过的文件。影子仓 add -A 扫整仓，不加这道闸就会把
        // 其它会话/用户自己的新文件当"快照后新增"删掉（实测缺陷）。
        // all=true 显式越闸（null=不设限），因为这是用户自己要求的整仓回滚。
        java.util.Set<Path> touched = all ? null
                : dev.harnessj.snapshot.TouchedFiles.of(app.store().messages(sid), wd);
        if (!all && touched.isEmpty()) {
            System.out.println("该会话没有通过 edit_file/write_file 改过文件，无内容可撤销。"
                    + "（bash 产物不在识别范围内；确要整仓回滚请加 --all / /revert all）");
            return false;
        }
        dev.harnessj.snapshot.SnapshotHook.RevertResult r =
                app.snapshots().forSession(sid, wd).revert(sid, to, touched);
        if (!r.done()) {
            // 原实现这里无条件打印"已撤销"，而 revert 其实因 head==null 静默 return 了
            System.out.println("未撤销：" + (r.reason() == null ? "回滚未产生任何文件变化" : r.reason()));
            return false;
        }
        System.out.println("已撤销到 " + to.substring(0, Math.min(8, to.length()))
                + "（还原 " + r.restored() + " 个、删除 " + r.deleted() + " 个"
                + (r.skipped() > 0 ? "，另有 " + r.skipped() + " 个非本会话文件未动" : "") + "）"
                + (r.reason() == null ? "" : "  " + r.reason()));
        return r.changed() > 0;
    }

    private static void revert(Opts o) {
        Assemble.Options ao = o.toAssembleOneShot();
        ao.yolo = true;
        Assemble.App app = Assemble.build(ao);
        try {
            doRevert(app, sessionId(app, o), o.steps(), o.all());
        } finally {
            app.onClose().run();
        }
    }

    private static void sessions(Opts o) {
        Assemble.Options ao = o.toAssembleOneShot();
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
        Assemble.App app = Assemble.build(o.toAssembleOneShot());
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
        Assemble.App app = Assemble.build(o.toAssembleOneShot());
        try {
            boolean ok = app.store().deleteSession(o.session);
            // 与 ServeCommand /api/delete 同口径：删除即收尾引擎侧的会话级计量缓存（§D1③）。
            app.engine().onSessionDeleted(o.session);
            System.out.println(ok ? "已删除会话 " + o.session : "会话不存在 " + o.session);
        } finally {
            app.onClose().run();
        }
    }

    /**
     * 会话表（{@code harness-j sessions}）。列名 {@code turns} 刻意保留英文标识符不改：
     * 它是机器可解析的表头，可能被脚本 grep。注意该值是<b>模型步数</b>而非轮次
     * （见 {@code Session#turns}），要轮数用 {@code SessionStore#turnCount}。
     */
    private static void printSessions(SessionStore store) {
        for (Session s : store.listSessions()) {
            // id 列宽 32：会话 id 现在是 cli-<13 位毫秒>-<6 位序号>-<pid36>（最长 29 字符）
            // 或 web-<13 位时间戳>，28 会让 workdir 列错位。
            System.out.printf("%-32s %-40s turns=%-4d in=%-8d cache=%d/%d out=%-6d hit=%.0f%% updated=%s%n",
                    s.id(), s.workDir(), s.turns(), s.inputTokens(), s.cacheRead(), s.cacheWrite(),
                    s.outputTokens(), Math.max(0, s.cacheHitRate()), s.updatedAt());
        }
    }

    /**
     * 空会话回收：{@code harness} 打开 REPL 却一句话没说就退出时，别在会话表里留一条空记录。
     *
     * <p>"重启即新会话"之后会话行是<b>装配期</b>建的（见 {@code Assemble.newSessionId}），
     * 于是"起来看一下就 /exit / Ctrl-D"也会攒出一条「未命名」空会话；它以 user-session 身份
     * 混进网页侧栏（{@code isUserSession} 只滤 sub- 前缀），攒多了列表就没法看了。
     *
     * <p>两个约束缺一不可：
     * <ul>
     *   <li>只回收<b>本次自动新建</b>的那条（{@code explicit == null}）。用户显式 {@code -s} 指定的
     *       会话即使空也是他要的目标，删掉等于把他的续跑入口抹了。</li>
     *   <li>删除必须走 store + engine 两处：{@code engine.onSessionDeleted} 收尾会话级计量缓存
     *       （与 /api/delete、{@code harness delete} 同口径），只删库会让缓存泄漏。</li>
     * </ul>
     * 包级可见只为让单测能直接打这条判据。
     */
    static void recycleEmptySession(Assemble.App app, String explicit) {
        String sid = app.sessionId();
        if (explicit != null || sid == null) return;
        if (!app.store().messages(sid).isEmpty()) return;
        app.store().deleteSession(sid);
        app.engine().onSessionDeleted(sid);
    }

    private static String sessionId(Assemble.App app, Opts o) {
        // 优先级：显式 -s → 装配层已建好/选定的进程会话 → 列表第一条（revert/compact 这类
        // 一次性命令，它们把 autoSession 关掉了，没有"本次会话"可依附）。
        // 旧实现没有中间那一级，直接从"列表第一条"猜：CLI 真正在跑的会话（Assemble 建/选的那条）
        // 与这里猜出来的可能不是一个——两处口径本就不同源，REPL 里 /revert /compact 因此
        // 有可能作用到隔壁会话上。现在以 App.sessionId() 为唯一事实源。
        if (o.session != null) return o.session;
        if (app.sessionId() != null) return app.sessionId();
        return app.store().listSessions().stream().findFirst().map(Session::id)
                .orElse(CliDefaults.DEF_SESSION_ID_PREFIX + Ids.next());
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
                  harness -d <dir>           # 交互 REPL；运行中输入=注入转向；/stop 或 Ctrl+C 中断
                        # 会话身份：每次启动都是一条新会话（cli-<时间戳>），不再按工作区反查历史
                        # ——旧实现取 sha256(workDir)，同一目录隔多少天重启都接上同一条老会话，
                        # 带着上周上下文跑新任务。要续跑先 harness sessions 查 id，再 -s <id>。
                  harness serve [port] [webDir] [--dir <工作区>]   # HTTP + SSE (默认 48080)
                        # 工作区＝新建会话的默认目录 + .harness 数据目录所在处；
                        # 缺省 $HARNESS_WORK_DIR（别名 HARNESS_WORKSPACE），再缺省才回落 cwd。
                        # bin/harness-j.sh 总会显式传 --dir，别依赖启动时的 pwd。
                        # serve 自身不建会话：页面点「新建」出 web-<ts>，IM 按绑定出 im-<…>。
                  harness bench              # 基准跑分（离线用确定性脚本，带 key 走真模型）
                  harness revert [-s sid] [--steps N|last] [--all]
                        # git 影子快照撤销。--steps N=回滚最近 N 轮（默认 1）；
                        # --all=不设本会话白名单限制、整仓回滚（bash 产物也只有这里能撤）
                        # 不给 -s 时取会话列表第一条（一次性命令没有"自己的会话"）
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
                        boolean mem, boolean noSnapshot, boolean all, int steps) {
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

        /**
         * 一次性子命令（revert / sessions / compact / delete）用的装配：这些命令只<b>操作既有会话</b>，
         * 不该在会话表里凭空落一条新记录。所以关掉装配层的 autoSession——
         * 于是 {@code App.sessionId()} 为 null，目标会话一律由 {@code -s} 指定，
         * 缺省时退回"列表第一条"（见 Main.sessionId）。
         * <p>真跑了 run/REPL 才需要"本次进程有一条自己的会话"，那条路走 toAssemble()。
         */
        Assemble.Options toAssembleOneShot() {
            Assemble.Options a = toAssemble();
            a.autoSession = false;
            return a;
        }
    }
}
