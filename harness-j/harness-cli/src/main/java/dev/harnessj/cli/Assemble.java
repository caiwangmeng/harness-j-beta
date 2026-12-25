package dev.harnessj.cli;

import dev.harnessj.common.CliDefaults;
import dev.harnessj.common.EngineDefaults;
import dev.harnessj.common.RepoPaths;
import dev.harnessj.engine.AgentEngine;
import dev.harnessj.engine.EngineConfig;
import dev.harnessj.event.EventBus;
import dev.harnessj.event.Events;
import dev.harnessj.llm.LlmClient;
import dev.harnessj.llm.MockLlmClient;
import dev.harnessj.llm.RetryPolicy;
import dev.harnessj.llm.RetryingLlmClient;
import dev.harnessj.llm.provider.AnthropicClient;
import dev.harnessj.llm.provider.OpenAICompatClient;
import dev.harnessj.observability.CostTracker;
import dev.harnessj.observability.FlushCoordinator;
import dev.harnessj.observability.RunLedger;
import dev.harnessj.observability.TimingCollector;
import dev.harnessj.permission.*;
import dev.harnessj.schema.ModelLimit;
import dev.harnessj.snapshot.ShadowGit;
import dev.harnessj.snapshot.SnapshotHook;
import dev.harnessj.store.InMemorySessionStore;
import dev.harnessj.store.SessionStore;
import dev.harnessj.store.SqliteSessionStore;
import dev.harnessj.tool.ToolRegistry;
import dev.harnessj.tool.Truncate;
import dev.harnessj.tool.builtin.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 纯手工装配（详细设计 §0 装配序列的完整版）：Provider(harness.json)→Retrying→CostTracker→
 * Store(SQLite/内存)→Registry(十件套工具)→Permission(grants 持久化)→Snapshot→Compaction→Engine。零框架。
 */
public final class Assemble {

    private static final dev.harnessj.log.Log log = dev.harnessj.log.Logs.get(Assemble.class);

    private static Map<String, String> fileVars;
    private static Map<String, String> jsonVars;

    private Assemble() {
    }

    public static App build(Options o) {
        if (o.config != null) ModelConfig.pointTo(o.config);
        EventBus bus = new EventBus();
        Path workDir = o.dir != null ? o.dir : defaultWorkDir();
        Path dataDir = workDir.resolve(CliDefaults.DEF_DATA_DIR);
        try {
            Files.createDirectories(dataDir);
        } catch (Exception ignore) {
        }

        // 2. Session（记忆容器）：SQLite 持久化优先，--mem 用内存。
        SessionStore store = o.memoryOnly
                ? new InMemorySessionStore()
                : new SqliteSessionStore(dataDir.resolve(CliDefaults.DEF_DB_FILE));

        // 1. Provider（大脑）→ Retrying → CostTracker。
        Resolved r = resolveModel(o);
        LlmClient provider = CliDefaults.PROTOCOL_ANTHROPIC.equals(r.protocol)
                ? new AnthropicClient(r.baseUrl, r.apiKey, promptCacheOn())
                : new OpenAICompatClient(r.baseUrl, r.apiKey);
        if (o.scriptedClient != null) provider = o.scriptedClient;
        LlmClient llm = new CostTracker(new RetryingLlmClient(provider, RetryPolicy.defaults()), store);

        // 4. Registry：四原语 + glob/grep（找文件/搜内容必须走有界检索，交给 bash find 会撞满 shell 超时）
        //    + todo/question/skill/task。[详细设计 §5.4]
        ToolRegistry registry = new ToolRegistry(new Truncate(dataDir));
        registry.register(new ReadTool());
        registry.register(new WriteTool());
        registry.register(new EditTool());
        registry.register(new GlobTool());
        registry.register(new GrepTool());
        registry.register(new BashTool());
        registry.register(new TodoTool(new dev.harnessj.tool.gateway.TodoSink() {
            @Override
            public void save(String sessionId, String todosJson) {
                store.saveTodos(sessionId, todosJson);
            }

            @Override
            public String load(String sessionId) {
                return store.loadTodos(sessionId);
            }
        }));
        QuestionManager questions = new QuestionManager(bus);
        // 提问等待必须 ≥ 人能读完 N 题选项并逐题作答的时间：旧值 120s 写死在 CliDefaults，
        // 多题场景一超时引擎就带着半截答案继续跑（表现为"没答完就开始"）。与审批同源可配。
        long questionTimeout = longConf("HARNESS_QUESTION_TIMEOUT_MS", EngineDefaults.DEF_QUESTION_TIMEOUT_MS);
        registry.register(new QuestionTool((id, sid, qs) -> questions.ask(dev.harnessj.ctx.Ctx.background(), id, sid, qs, questionTimeout)));
        registry.register(new ReadSkillTool());
        registry.register(new WebFetchTool());   // P0：网页抓取收口（替代 bash curl 试探）
        TaskTool taskTool = new TaskTool();
        registry.register(taskTool);
        // MCP 暂未接入：harness.json 的 mcp 段与 .harness/mcp.json 均被忽略（后续里程碑再开）。

        // 权限：内置默认集/yolo + harness.json permission 节（后者赢）+ 持久化 always 授权。
        RuleSet rules = o.yolo ? RuleSet.yolo() : RuleSet.defaults();
        int cfgRules = rules.applyPermission(permissionEntries(r.permission));
        if (cfgRules > 0) log.info("permission 节生效 {} 条覆盖规则（内置默认集之后追加）", cfgRules);
        DefaultPermissionEngine permission = new DefaultPermissionEngine(rules, store.loadGrants(), store::saveGrant);
        ApprovalManager approvals = new ApprovalManager(bus);
        approvals.bindGrant(permission);

        // 快照钩子：家目录工作区自动关闭（防 git add -A 全盘扫描）。
        boolean homeDir = workDir.toAbsolutePath().equals(Path.of(RepoPaths.home()).toAbsolutePath());
        if (homeDir && !o.noSnapshot) log.warn("工作区=家目录，快照已自动关闭（请在项目目录启动，避免 git add -A 全盘扫描）");
        // of() 而非 new：同一工作区复用同一实例（共享 init/index/熔断状态），不同工作区各自独立
        // —— 会话切目录后 forSession() 会取到对应目录的实例，快照范围与工具写入范围这才对得上。
        SnapshotHook snapshots = (o.noSnapshot || homeDir) ? SnapshotHook.noop() : ShadowGit.of(workDir, dataDir);
        // 快照告警接进总线（P10：事件形态属装配决策，snapshot 模块自身不依赖 harness-event）。
        // 这三行整块删掉即可让本模块只留日志、不进总线，核心与 snapshot 都不用改。
        snapshots.setAlertSink(a -> bus.publish(new Events.ErrorOccurred(
                a.sessionId(), "snapshot:" + a.kind(),
                a.workTree() + " :: " + a.detail())));
        log.info("snapshot policy {}",
                snapshots instanceof ShadowGit sg ? sg.policy().describe() : "off");

        ModelLimit limit = r.limit != null ? r.limit : ModelLimits.of(o.model);
        // 审批等待上限与「拒绝后是否继续跑」必须可配：
        // 旧代码这里硬塞 CliDefaults.DEF_RUN_TIMEOUT_MS(120s) 当 approvalTimeoutMs —— 语义串了，
        // 导致 EngineDefaults.DEF_APPROVAL_TIMEOUT_MS 改了根本不生效（实测两次审批超时都精确 120s）；
        // 而 continueLoopOnDeny 硬编码 false，一次没人点的审批 = 整轮作废（实测扔掉 33 / 53 轮）。
        long approvalTimeout = longConf("HARNESS_APPROVAL_TIMEOUT_MS", EngineDefaults.DEF_APPROVAL_TIMEOUT_MS);
        boolean continueOnDeny = boolConf("HARNESS_CONTINUE_ON_DENY", true);
        // 提前交卷补发：默认关。mock 测试的最后一步与真实交卷形状完全同貌
        // （stop + 零工具 + 短文本 + output>0，实测打断 2 个既有测试），
        // 任何文本判据都分不开 —— 隔离只能靠这个开关。
        boolean prematureNudge = boolConf("HARNESS_PREMATURE_NUDGE", false);
        EngineConfig cfg = new EngineConfig(o.model, limit, workDir,
                o.thinking, o.plan, o.turns, approvalTimeout, continueOnDeny, r.compaction, prematureNudge);
        // 摘要/压缩走 small_model（若配置了），预留量随 compaction.reserved 走。[OC small_model]
        String compModel = o.smallModel != null ? o.smallModel : o.model;
        ModelLimit compLimit = o.smallLimit != null ? o.smallLimit : limit;
        dev.harnessj.context.SummaryCompactor.CompactionService compaction =
                new dev.harnessj.context.SummaryCompactor.Llm(llm, store, compLimit, compModel,
                        r.compaction.reserved(compLimit), r.compaction.protectLastTurns(),
                        r.compaction.tailBudgetRatio(), r.compaction.tailCeilingRatio(),
                        r.compaction.tailBudgetTokens(), r.compaction.tailCeilingTokens());

        // 生效配置快照（每次装配一条 INFO）：层级 merge 后的最终值 + 每个字段的来源层 + 两个派生量，
        // 让「运行时到底按哪份配置在压缩」可被直接回答，而不是靠猜 harness.json 的覆盖顺序。
        log.info("effective config model={} protocol={} limit={} small={} snapshot={} yolo={} plan={} "
                        + "thinking={} maxTurns={} | compaction[{}] | sources={}",
                o.model, r.protocol, r.limit == null ? "unknown" : r.limit.context(), o.smallModel == null ? o.model : o.smallModel,
                homeDir || o.noSnapshot ? "off" : "shadow-git", o.yolo, o.plan, o.thinking, o.turns,
                cfg.compaction().describe(cfg.limit()),
                r.compactionSources);

        // 启动校验·阶段二：必须放在这里而不是更前面——Assemble 是「编译期常量 × harness.json 覆盖」
        // 的唯一合并点，只有 cfg.compaction() 拿到的是生效值；拿 ModelConfig.CompactionCfg 校验会漏掉
        // "显式配了非法值"这一类（其字段全装箱，null 只代表该层未声明）。校验不过则 exit 2。
        StartupGuards.checkConfigOrDie(cfg.compaction(), cfg.limit());

        AgentEngine engine = new AgentEngine(llm, registry, store, permission, approvals, bus, cfg,
                snapshots, compaction);
        taskTool.bindRunner(engine); // 破 tools↔engine 环（AgentRunner 注入）。[JC 约束]

        // 计时采集（横切，需求：页面要知道"这个 bash 跑了多久 / 这句话等了多久"）。
        // 必须先 use 再 attach：use 让 registry 的 execute 两侧给出真实执行区间，attach 让它拿到
        // run 边界与人工挂起。装配漏在这里之外（比如忘了 use）就是静默无计时，故下面打一条 INFO 自检。
        TimingCollector timings = new TimingCollector(bus, store);
        registry.use(timings);
        timings.attach();
        log.info("timing attached middleware={} tickAfterMs={}（页面耗时/心跳依赖此装配）",
                registry.middlewares().contains(timings), TimingCollector.DEF_TICK_AFTER_MS);

        new TerminalReporter(bus).attach();

        // 落库统一出口（需求："进程 stop 时把业务数据 / 观测数据 / 日志全部落库"）。
        // 编排机制在 observability（可被任意入口复用），这里只负责「落什么、按什么序落」——
        // 只有装配层同时看得见 store / timings / bus / RunLog，故注册点必须在此。
        // timings 可为 null（eval/bench 只跑引擎不开观测）：那时封存步骤自然跳过，见下面 register。
        RunLedger ledger = new RunLedger(bus).attach();
        FlushCoordinator flusher = new FlushCoordinator(
                (scope, rep) -> FlushSinks.reportExit(store, scope, rep), 0, 0);
        registerFlushSteps(flusher, store, timings, ledger);

        // 每轮 run 结束也收一次尾（RUN_END 档：只封该会话残留的计时现场 + 刷日志流，
        // 不 checkpoint、不关流）。价值两处：① 长驻 serve 里 tail -f 立刻看得到尾行；
        // ② 上一轮若有"没发 RunDone 就死掉"的残留，下一轮结束就顺手封掉，不会攒到退出时
        //    一次性补（那时预算最紧）。
        //
        // 必须 subscribeAll 且注册在 timings.attach() <b>之后</b>，两个条件缺一就少数据：
        // EventBus.publish 先跑类型订阅、再跑通配订阅（见 EventBus 源码），而 TimingCollector
        // 是通配订阅者 —— 它靠 RunDone 自己算分解并发 RunTiming 事件。若这里写成
        // subscribe(RunDone.class)，就会抢在采集器之前把这条 run 封存摘除，finish() 拿到 null
        // 直接 return：页面本轮耗时、/api/timing 的 runDetail 全部静默消失
        // （实测症状就是"一次 run 收尾给出 0 条分解"）。顺序契约由 TimingWiringTest 钉住。
        bus.subscribeAll(e -> {
            if (e instanceof dev.harnessj.event.Events.RunDone d) {
                flusher.flush(dev.harnessj.common.FlushScope.RUN_END, d.sessionId());
            }
        });

        // 日志后端的关闭权交给核心（键名契约见 d-interface/harness-probe 的 PROP_LOG_OWNER）。
        // 探针的 ExitReport 原本在自己的 shutdown hook 里反射调 Logs.shutdown()，而 hook 之间
        // 并发启动、先后不可控 —— 它抢先关掉 LoggerContext，flush 后半程（尤其 wal_checkpoint
        // 那条"回放了 280KB"的留痕）会整段消失。置了这个键，探针看到就让路。
        // 只有核心装配路径设它：探针单独跑（HARNESS_PROBE=on 的一次性命令）时没人设，仍自己关。
        // 字面量而不是引用契约常量：harness-cli 不依赖 harness-probe（探针是 -javaagent 外挂，
        // CR-11.2 不让核心链路 compile 它），一致性由 FlushOwnershipTest 在构建期钉住。
        System.setProperty("harness.log.owner", "core");

        // 把退出收尾挂到进程<b>唯一</b>的 shutdown hook 上（见 RunLog.onExit）：让"页面点停止"、
        // "Ctrl-C"、"kill / harness-j-stop.sh" 三条路收口到同一份收尾代码。
        AutoCloseable storeClose = store instanceof AutoCloseable ac ? ac : null;
        RunLog.onExit(() -> {
            flusher.flush(dev.harnessj.common.FlushScope.PROCESS_EXIT);
            if (storeClose != null) {
                try {
                    storeClose.close();   // SqliteSessionStore.close() 内部还会自己 checkpoint 一次
                } catch (Exception closeFailed) {
                    // 不上抛：checkpoint 已在 flush 的 store-checkpoint 步骤里做过并记进报告，
                    // 这里只是释放连接。此刻日志流可能已关，所以走 stdout 留痕（CR-7）。
                    System.out.println("[flush] 关库连接失败（数据已 checkpoint，不影响落库）: " + closeFailed);
                }
            }
        });

        // 会话身份：本次进程挂在哪个 session 上。见 newSessionId() 的注释——刻意<b>不</b>按 workDir
        // 派生稳定 id（旧实现 sha256(workDir) 让隔多少天重启都撞回同一条老会话）。
        // sid 为 null = 装配层不负责会话（serve：会话由页面「新建」/IM 绑定显式创建）。
        String sid = o.session != null && !o.session.isBlank() ? o.session
                : o.autoSession ? newSessionId() : null;
        if (sid != null) {
            if (store.session(sid).isEmpty()) {
                store.create(sid, workDir.toString(), o.model);
            }
            dev.harnessj.context.PromptComposer.reloadSkills(sid, workDir);
        }
        return new App(engine, store, bus, approvals, permission, registry, questions, snapshots,
                dataDir, sid, timings, flusher, ledger, () -> {
            // 先跑统一收尾（幂等：serve 的 /api/shutdown 或 shutdown hook 已跑过时这里直接返回 false）
            boolean ran = flusher.flush(dev.harnessj.common.FlushScope.PROCESS_EXIT);
            if (!ran) log.debug("onClose: flush 已由别处完成或本轮无适用步骤 dataDir={}", dataDir);
            timings.close();   // 定时器线程是 daemon，不关也不会挂住 JVM；显式关是为了退出时不再空转
            if (store instanceof AutoCloseable ac) {
                try {
                    ac.close();
                } catch (Exception closeFailed) {
                    // 不上抛：checkpoint 已由 flush 的 store-checkpoint 步骤做过并记进报告，
                    // 这里只是释放连接。但完全静默违反 CR-7（吞之前必须留痕），而此刻日志流
                    // 可能已被 runlog-close 关掉，所以走 stdout —— 停服时运维只看得到控制台。
                    System.out.println("[flush] 关库连接失败（数据已 checkpoint，不影响落库）: " + closeFailed);
                }
            }
        });
    }

    /**
     * 注册收尾步骤（执行序见各步 phase，同档按注册序）。
     *
     * <p>为什么不写进 observability 的一个 {@code installAll(store, runlog)} 里：RunLog 在 cli 模块，
     * 反向依赖会破层。装配层是唯一同时看得见三者的地方，这也是既有先例
     * （{@code CostTracker}/{@code TimingCollector} 都在此接线）。
     *
     * <p>每步都<b>自带 scope 判断</b>而不是让 coordinator 分档跑：RUN_END 与 PROCESS_EXIT 共享
     * 大半步骤（都要封计时、都要刷日志），差异只在"关流/关库/checkpoint"这三下。
     * 用两个步骤清单会把这段公共逻辑抄两遍——两份清单必然漂移，正是本次要修的"stop 时没人落库"。
     */
    private static void registerFlushSteps(FlushCoordinator f, SessionStore store,
                                           TimingCollector timings, RunLedger ledger) {
        // 1) 让在途 run 停下来（仅退出）：取消 → 等它自己走完 finally 的安全落库路径
        //    （引擎在 RunDone 前已 prune + 落 observation）。等不到就交给下一步封存，
        //    绝不硬 interrupt 别人正在写库的线程。run-end 时"在途"就是它自己，故不参与。
        f.register(FlushCoordinator.exitOnly("quiesce-runs", FlushCoordinator.Step.PHASE_QUIESCE,
                (deadlineMs, session) -> {
                    long left = (long) ((deadlineMs - System.currentTimeMillis())
                            * dev.harnessj.common.FlushDefaults.DEF_EXIT_INFLIGHT_RATIO);
                    ledger.settle(System.currentTimeMillis() + Math.max(0, left));
                }));

        // 2) 观测数据（两档都做）：没发 RunDone 的 run 补一条 run_timing（带 sealedBy/inFlight），
        //    否则库里那次运行一条记录都没有 —— 恰是最该留证据的一次。
        //    session 非空时只封那个会话（serve 多会话并发，别的会话现场还在涨，封了就是假数据）。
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
            public void run(dev.harnessj.common.FlushScope scope, long deadlineMs, String session) {
                if (timings == null) return;   // 未装配观测件（eval/bench）：无数据可封
                timings.sealUnfinished(session, scope.tag, 0);
            }
        });

        // 3) 日志刷盘（两档都做）：把没换行的尾行落进文件。run-end 也刷，"实时 tail -f"才真实时；
        //    这一步同时把 FlushCoordinator 刚打的汇总行推下去，报告链路的留痕才不会只在控制台里。
        f.register(new FlushCoordinator.Step() {
            @Override
            public String name() {
                return "runlog-flush";
            }

            @Override
            public int phase() {
                return FlushCoordinator.Step.PHASE_LOG_FLUSH;
            }

            @Override
            public void run(dev.harnessj.common.FlushScope scope, long deadlineMs, String session) {
                int n = RunLog.flushStreams();
                log.debug("runlog flush streams={} scope={}", n, scope.tag);
            }
        });

        // 4) 关 RunLog 的 tee/stderr 流（仅退出）。log4j2 <b>后端</b>不在这关：统一由
        //    RunLog 的 shutdown hook 在整条序列之后兜一次 Logs.shutdown()，理由是
        //    "探针现在把日志关闭权让给了核心"（harness.log.owner=core）—— 若只靠这一步，
        //    flush 中途抛异常就再没人关后端，bufferedIO 里的尾部日志会整段丢掉，
        //    而那正是最需要看日志的时刻（FlushOwnershipTest 钉住这条）。
        // 5) SQLite WAL 回放进主库（仅退出）。排在所有会写 event 的步骤之后 ——
        //    顺序错了就等于把最新几行留在 -wal 里等下一次开库才搬（拷主库取证会少数据）。
        //    内存 store 无"介质"可落（--mem 的语义就是随进程消失），走默认 no-op 返回 null。
        //    它跑在 runlog-close <b>之前</b>：checkpoint 自己要打一条"回放了 N 字节"的 INFO，
        //    日志流先关掉这条就只进控制台、进不了文件。
        f.register(FlushCoordinator.exitOnly("store-checkpoint", FlushCoordinator.Step.PHASE_STORE,
                (deadlineMs, session) -> store.checkpoint(deadlineMs)));

        // 6) 关 RunLog 的 tee/stderr 流（仅退出），收尾序列的最后一环：写"process exit"尾行 + close。
        //    必须在报告（PHASE_REPORT）之后 —— 报告要读到的"最后一行"是会话真实停机时那一行，
        //    不该被我们的尾注盖掉。日志后端由 hook 在其后统一关（见 RunLog.closeSafely）。
        f.register(FlushCoordinator.exitOnly("runlog-close", FlushCoordinator.Step.PHASE_LOG_CLOSE,
                (deadlineMs, session) -> RunLog.closeByFlusher()));
    }

    /**
     * 模型解析：优先 harness.json（opencode 全局 JSON 风格），否则环境变量/config/harness.conf 兜底。
     */
    private static Resolved resolveModel(Options o) {
        if (o.scriptedClient != null || CliDefaults.PROTOCOL_MOCK.equals(o.provider)) return mock(o);
        ModelConfig mc = ModelConfig.get();
        if (!mc.isEmpty() && (CliDefaults.DEF_PROVIDER.equals(o.provider) || mc.hasProvider(o.provider))) {
            ModelConfig.Binding b = pick(mc, o);
            if (b == null && o.modelSet) {
                throw new IllegalStateException("--model " + o.model + " 不在 " + CliDefaults.DEF_CONFIG_FILE
                        + " 中；可用: " + mc.refs());
            }
            if (b != null) {
                if (CliDefaults.PROTOCOL_MOCK.equals(b.protocol())) {
                    o.model = b.modelId();
                    if (o.scriptedClient == null) o.scriptedClient = demoScript();
                    // mock 也吃 permission/compaction/limit 三节（离线演示同样可验证配置）
                    log.debug("binding ref={} protocol=mock permission+={}", b.ref(), b.permission().size());
                    return new Resolved(CliDefaults.PROTOCOL_MOCK, "n/a", "n/a", b.modelId(),
                            b.limit().context() > 0 ? b.limit() : null,
                            toCompaction(b.compaction()), b.permission());
                }
                String base = first(b.baseUrl(), env("HARNESS_BASE_URL"));
                String key = first(b.apiKey(), envKey(b.protocol()));
                if (base == null)
                    throw new IllegalStateException("provider " + b.providerId() + " 缺 options.baseURL（" + CliDefaults.DEF_CONFIG_FILE + "）");
                if (key == null)
                    throw new IllegalStateException("provider " + b.providerId() + " 缺 apiKey（options.apiKey / {env:VAR} / "
                            + (b.anthropic() ? "HARNESS_API_KEY|ANTHROPIC_API_KEY" : "HARNESS_API_KEY|OPENAI_API_KEY") + "）");
                o.model = b.modelId();
                ModelLimit lim = b.limit().context() > 0 ? b.limit() : ModelLimits.of(b.modelId());
                ModelConfig.Binding s = mc.small();
                if (s != null && !s.ref().equals(b.ref())) {
                    o.smallModel = s.modelId();
                    o.smallLimit = s.limit().context() > 0 ? s.limit() : ModelLimits.of(s.modelId());
                }
                EngineConfig.Compaction cmp = toCompaction(b.compaction());
                log.debug("binding ref={} protocol={} ctx={} out={} small={} permission+={} compaction.auto={}",
                        b.ref(), b.protocol(), lim.context(), lim.output(), o.smallModel,
                        b.permission().size(), cmp.auto());
                if (!cmp.auto())
                    log.warn("compaction.auto=false：溢出不自动压缩，必要时用 /compact 手动触发");
                return new Resolved(b.protocol(), base, key, b.modelId(), lim, cmp, b.permission(),
                        b.compactionSources());
            }
        }
        return legacy(o);
    }

    /** 选哪条绑定：--provider &lt;id&gt; 指定 provider，--model 可为 provider/model 或裸 model，否则顶层 model。 */
    private static ModelConfig.Binding pick(ModelConfig mc, Options o) {
        String p = CliDefaults.DEF_PROVIDER.equals(o.provider) ? null : o.provider;
        String model = o.modelSet ? o.model : null;
        if (p != null && mc.hasProvider(p)) return mc.inProvider(p, first(model, mc.defaultRef()));
        if (model != null) return mc.resolve(model);
        ModelConfig.Binding b = mc.def();
        return b != null ? b : (p != null ? mc.inProvider(p, null) : null);
    }

    /** compaction 节 → 引擎配置（未声明的字段取内置默认）。 */
    private static EngineConfig.Compaction toCompaction(ModelConfig.CompactionCfg c) {
        if (c == null) return EngineConfig.Compaction.defaults();
        return new EngineConfig.Compaction(c.auto() == null || c.auto(),
                c.reserved() == null ? 0 : c.reserved(),
                // 未声明 → 0（不覆盖），让 prune 保护区走 usable×prune_protect_ratio；显式配置才用绝对值。
                c.preserveRecentTokens() == null ? 0 : c.preserveRecentTokens(),
                c.prune() == null || c.prune(),
                c.threshold() == null ? dev.harnessj.common.ContextDefaults.DEF_COMPACTION_THRESHOLD
                        : c.threshold(),
                c.protectLastTurns() == null ? dev.harnessj.common.ContextDefaults.DEF_COMPACTION_PROTECT_LAST_TURNS
                        : c.protectLastTurns(),
                c.tailBudgetRatio() == null ? dev.harnessj.common.ContextDefaults.DEF_TAIL_BUDGET_RATIO
                        : c.tailBudgetRatio(),
                c.tailCeilingRatio() == null ? dev.harnessj.common.ContextDefaults.DEF_TAIL_CEILING_RATIO
                        : c.tailCeilingRatio(),
                c.tailBudgetTokens() == null ? 0 : c.tailBudgetTokens(),
                c.tailCeilingTokens() == null ? 0 : c.tailCeilingTokens(),
                c.viewWatermarkRatio() == null ? dev.harnessj.common.ContextDefaults.DEF_VIEW_WATERMARK_RATIO
                        : c.viewWatermarkRatio(),
                c.viewProtectTurns() == null ? dev.harnessj.common.ContextDefaults.DEF_VIEW_PROTECT_TURNS
                        : c.viewProtectTurns(),
                c.pruneProtectRatio() == null ? dev.harnessj.common.ContextDefaults.DEF_PRUNE_PROTECT_RATIO
                        : c.pruneProtectRatio());
    }

    /** mock：无网络 demo（顶层 permission/compaction 节仍然生效）。 */
    private static Resolved mock(Options o) {
        if (o.scriptedClient == null) o.scriptedClient = demoScript();
        if (env("HARNESS_MODEL") != null) o.model = env("HARNESS_MODEL");
        ModelConfig mc = ModelConfig.get();
        return new Resolved(CliDefaults.PROTOCOL_MOCK, "n/a", "n/a", o.model, null,
                toCompaction(mc.compaction()), mc.permission());
    }

    /**
     * 兜底路径（无 harness.json 时）：auto → env 里有 key 走 openai 兼容（base url 可指智谱/DeepSeek），否则 mock。
     */
    private static Resolved legacy(Options o) {
        String p = o.provider;
        if (CliDefaults.DEF_PROVIDER.equals(p) && env("HARNESS_PROVIDER") != null) p = env("HARNESS_PROVIDER");
        if (CliDefaults.DEF_PROVIDER.equals(p)) {
            if (env("HARNESS_API_KEY") != null || env("OPENAI_API_KEY") != null || env("ZHIPU_API_KEY") != null
                    || env("DEEPSEEK_API_KEY") != null) {
                p = "openai";
            } else if (env("ANTHROPIC_API_KEY") != null) {
                p = "anthropic";
            } else {
                p = "mock";
            }
        }
        if ("mock".equals(p)) return mock(o);
        String base = "anthropic".equals(p) ? CliDefaults.DEF_BASE_URL_ANTHROPIC : CliDefaults.DEF_BASE_URL_OPENAI;
        String key = envKey(p);
        if (CliDefaults.DEF_BASE_URL_OPENAI.equals(base) && env("ZHIPU_API_KEY") != null) {
            base = CliDefaults.DEF_BASE_URL_ZHIPU; // 智谱 OpenAI 兼容端点
        }
        if (env("HARNESS_BASE_URL") != null) base = env("HARNESS_BASE_URL");
        if (o.baseUrl != null) base = o.baseUrl;
        String model = first(o.modelSet ? o.model : null, env("HARNESS_MODEL"),
                "anthropic".equals(p) ? CliDefaults.DEF_MODEL_ANTHROPIC : CliDefaults.DEF_MODEL_OPENAI_COMPAT);
        if (model != null) o.model = model;
        if (key == null)
            throw new IllegalStateException("provider=" + p + " 但无 API key（" + CliDefaults.DEF_CONFIG_FILE
                    + " 或 HARNESS_API_KEY/OPENAI_API_KEY/ZHIPU_API_KEY/ANTHROPIC_API_KEY）");
        return new Resolved(p, base, key, o.model, null,
                toCompaction(ModelConfig.get().compaction()), ModelConfig.get().permission());
    }

    private static String envKey(String protocol) {
        return CliDefaults.PROTOCOL_ANTHROPIC.equals(protocol)
                ? first(env("HARNESS_API_KEY"), env("ANTHROPIC_API_KEY"))
                : first(env("HARNESS_API_KEY"), env("OPENAI_API_KEY"), env("ZHIPU_API_KEY"), env("DEEPSEEK_API_KEY"));
    }

    /**
     * 一次模型解析结果：协议 + 端点 + 密钥 + 真实模型名 + 限额 + 压缩策略 + 权限覆盖。
     * 限额为 null 时按名字兜底；无 harness.json 时压缩/权限走内置默认。
     */
    private static final class Resolved {
        final String protocol;
        final String baseUrl;
        final String apiKey;
        final String model;
        final ModelLimit limit;
        final EngineConfig.Compaction compaction;
        final List<ModelConfig.PermissionRule> permission;
        /** compaction 各字段的来源层（观测用；无 harness.json 时为「内置默认」）。 */
        final String compactionSources;

        Resolved(String protocol, String baseUrl, String apiKey, String model, ModelLimit limit,
                 EngineConfig.Compaction compaction, List<ModelConfig.PermissionRule> permission) {
            this(protocol, baseUrl, apiKey, model, limit, compaction, permission, "内置默认");
        }

        Resolved(String protocol, String baseUrl, String apiKey, String model, ModelLimit limit,
                 EngineConfig.Compaction compaction, List<ModelConfig.PermissionRule> permission,
                 String compactionSources) {
            this.protocol = protocol;
            this.baseUrl = baseUrl;
            this.apiKey = apiKey;
            this.model = model;
            this.limit = limit;
            this.compaction = compaction != null ? compaction : EngineConfig.Compaction.defaults();
            this.permission = permission != null ? permission : List.of();
            this.compactionSources = compactionSources != null ? compactionSources : "内置默认";
        }
    }

    /** permission 节转 RuleSet.applyPermission 需要的三元组。 */
    private static List<String[]> permissionEntries(List<ModelConfig.PermissionRule> rules) {
        List<String[]> out = new ArrayList<>(rules.size());
        for (ModelConfig.PermissionRule r : rules) out.add(new String[]{r.tool(), r.pattern(), r.action()});
        return out;
    }

    /**
     * MockLlmClient 无网络 demo。
     */
    private static MockLlmClient demoScript() {
        return new MockLlmClient()
                .then(new dev.harnessj.schema.LlmEvent.ToolCallReady("c1", "bash",
                                "{\"command\":\"echo harness-j engine up\"}"),
                        new dev.harnessj.schema.LlmEvent.Finish(dev.harnessj.schema.Message.FINISH_TOOL_CALLS,
                                new dev.harnessj.schema.Message.Usage(120, 20, 0, 0, 0)))
                .then(new dev.harnessj.schema.LlmEvent.TextStart(),
                        new dev.harnessj.schema.LlmEvent.TextDelta("任务完成：已运行 echo。"),
                        new dev.harnessj.schema.LlmEvent.TextEnd(),
                        new dev.harnessj.schema.LlmEvent.Finish(dev.harnessj.schema.Message.FINISH_STOP,
                                new dev.harnessj.schema.Message.Usage(140, 15, 0, 0, 0)));
    }

    private static synchronized Map<String, String> fileVars() {
        if (fileVars == null) fileVars = loadConf();
        return fileVars;
    }

    /**
     * 非模型项（JAVA_HOME/ASR/PROMPT_CACHE）仍走 conf：查找顺序
     * $HARNESS_CONF → ./config/harness.conf → ../config/harness.conf。模型项见 {@link ModelConfig}。
     */
    private static java.util.Map<String, String> loadConf() {
        Map<String, String> m = new java.util.HashMap<>();
        List<Path> cands = new java.util.ArrayList<>();
        String c = System.getenv("HARNESS_CONF");
        Path dir = defaultWorkDir();   // 不用 user.dir：pwd 漂移会让 conf 静默读不到
        if (c != null && !c.isBlank()) cands.add(Path.of(c));
        cands.add(dir.resolve("config/harness.conf"));
        if (dir.getParent() != null) cands.add(dir.getParent().resolve("config/harness.conf"));
        for (Path f : cands) {
            if (!Files.isRegularFile(f)) continue;
            try {
                for (String line : Files.readAllLines(f)) {
                    String l = line.strip();
                    if (l.isEmpty() || l.startsWith("#")) continue;
                    int eq = l.indexOf('=');
                    if (eq <= 0) continue;
                    m.put(l.substring(0, eq).strip(),
                            // 展开 ~/$HOME/$HARNESS_REPO_ROOT：conf 是 shell 语法，脚本 source 时会自动展开，
                            // 而这里逐行自解析不会 —— 不补这一步，IDE/裸 java -jar 起进程时
                            // conf 里写的 "~/x" 就是个字面量路径（换机器/换账号必挂）。
                            RepoPaths.expandVars(l.substring(eq + 1).strip().replaceAll("^\"|\"$|'$", "")));
                }
                log.info("已加载 legacy 配置 {}", f);
                return m;
            } catch (Exception ignore) {
            }
        }
        return m;
    }

    /**
     * 供边缘层（serve 的语音入口等）读配置：环境变量优先，其次 config/harness.conf，最后 harness.json 派生值。
     */
    public static String conf(String key) {
        return env(key);
    }

    private static String env(String k) {
        String v = System.getenv(k);
        if (v != null && !v.isBlank()) return v;
        v = fileVars().get(k);
        if (v == null || v.isBlank()) v = jsonVars().get(k);
        return v == null || v.isBlank() ? null : v;
    }

    /** 数值型配置（env → harness.conf → harness.json 同名 key），非法/缺失回落默认值。 */
    private static long longConf(String key, long def) {
        String v = env(key);
        if (v == null) return def;
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException bad) {
            log.warn("配置 {}={} 不是合法数字，回落默认 {}", key, v, def);
            return def;
        }
    }

    /** 布尔型配置：1/true/yes/on 为真，其余显式值视为假；缺失回落默认值。 */
    private static boolean boolConf(String key, boolean def) {
        String v = env(key);
        if (v == null) return def;
        String s = v.trim().toLowerCase();
        if (s.isEmpty()) return def;
        return "1".equals(s) || "true".equals(s) || "yes".equals(s) || "on".equals(s);
    }

    /** harness.json 的默认模型绑定翻译成 HARNESS_* 语义，供 ASR 等沿用旧读取方式。 */
    private static synchronized Map<String, String> jsonVars() {
        if (jsonVars == null) {
            Map<String, String> m = new java.util.HashMap<>();
            ModelConfig.Binding b = ModelConfig.get().def();
            if (b != null) {
                if (b.baseUrl() != null) m.put("HARNESS_BASE_URL", b.baseUrl());
                if (b.apiKey() != null) m.put("HARNESS_API_KEY", b.apiKey());
                m.put("HARNESS_MODEL", b.modelId());
                m.put("HARNESS_PROVIDER", b.protocol());
            }
            jsonVars = m;
        }
        return jsonVars;
    }

    /**
     * Anthropic 提示缓存开关（tools + system 段尾打 cache_control）。默认开，HARNESS_PROMPT_CACHE=0 关。
     */
    private static boolean promptCacheOn() {
        String v = env("HARNESS_PROMPT_CACHE");
        return v == null || !"0".equals(v.strip());
    }

    private static String first(String... vs) {
        for (String v : vs) if (v != null) return v;
        return null;
    }

    /**
     * 装配级工作区缺省值：{@code HARNESS_WORK_DIR}（别名 {@code HARNESS_WORKSPACE}）→ 否则 user.dir。
     * <p>刻意不只用 user.dir：serve 常驻，而 user.dir 取决于「谁在哪个目录敲了这条命令」，
     * 在家目录误启动一次就会让之后所有新建会话落在 ~（实测踩过）。启动器现在总会导出该变量。
     */
    public static Path defaultWorkDir() {
        String v = System.getenv(CliDefaults.DEF_WORK_DIR_ENV);
        if (v == null || v.isBlank()) v = System.getenv(CliDefaults.DEF_WORKSPACE_ENV);
        if (v == null || v.isBlank()) return Path.of(System.getProperty("user.dir"));
        return Path.of(RepoPaths.expandHome(v)).toAbsolutePath().normalize();
    }

    /**
     * 本次进程的新会话 id：{@code cli-<Ids.next()>-<pid36>}，字典序即时间序。
     *
     * <p>为什么带上 pid 而不是直接用 {@code Ids.next()}：后者的序号是<b>进程内</b> AtomicLong，
     * 两个进程在同一毫秒各自取号会撞。这里又用 {@code INSERT OR IGNORE} 建会话（防重复 create
     * 清零已累计的 turns/cost），所以撞上不会报错——而是<b>静默复用</b>另一进程那条会话，
     * 恰好退回到本次要修的缺陷形状。时间戳+pid 才是跨进程唯一的二元组。
     *
     * <p><b>刻意不再按 workDir 哈希派生稳定 id</b>。旧实现是
     * {@code "cli-" + sha256(workDir.toRealPath()) 前 6 字节}——输入里只有工作区绝对路径，没有任何
     * 时间/进程成分，于是同一个目录无论隔多少天重启都算出同一个 id，命中库里那条老会话直接复用
     * （实测一条会话从 12-22 攒到 12-25、750 条消息，跨三次重启"续跑"，而这并非用户想要的）。
     * 会话与目录的绑定仍在 session.workdir 上（revert / 快照 / 工具都照它走），
     * 变的只是"重启即新会话"这一层身份。
     *
     * <p>要回到旧行为（同目录接着聊）显式给 {@code -s <sid>}，先 {@code harness sessions} 查 id；
     * 装配层不再自作主张替你挑历史。
     */
    private static String newSessionId() {
        // Ids.next() 给"毫秒时间戳 + 进程内序号"（同进程连装两次也不撞），后缀 pid 的 36 进制
        // 补上跨进程那一维——两者缺一都会让新会话静默落回别人的行（见上面注释）。
        return CliDefaults.DEF_CLI_SESSION_PREFIX + dev.harnessj.schema.Ids.next()
                + "-" + Long.toString(ProcessHandle.current().pid(), 36);
    }

    /**
     * 装配产物。
     *
     * <p>{@code sessionId} 是装配层为<b>本次进程</b>建好/选定的会话（CLI run / REPL 用），
     * 可为 null——serve 这类多会话长驻入口没有"进程级会话"概念（会话由页面新建、IM 绑定各自创建），
     * 所以装配阶段刻意不建，免得每启一次就往会话表塞一条没人认领的记录。
     *
     * <p>{@code timings} 是计时采集器（页面读"这条命令跑了多久 / 这句话等了多久"靠它）。
     * 刻意声明成可空而不是必填非 null：serve 之外还有 eval/bench 之类只跑引擎、不开 Web 的入口，
     * 计时属可选观测，缺了页面退回本地走秒即可，绝不该因为观测件缺失而让引擎起不来。
     * 但<b>不要在 App 上开一个不传 timings 的便捷构造</b>——实测那样会让装配点漏传参数时
     * 静默编译通过、页面一直拿不到计时（正是这次踩的坑）。要空就显式传 null。
     *
     * <p>{@code flusher} 是落库统一出口（进程 stop / 一轮结束的收尾编排），{@code ledger} 是它的
     * "还有谁在跑"数据源。两者都<b>必须</b>出现在 App 上：入口层（serve 的 /api/shutdown、IM 收尾）
     * 拿不到它们就只能各自再实现一遍 flush，那正是本需求要消掉的分叉。
     * 二者永不 null（装配里就地 new），但 {@code timings} 仍可空——观测件缺席不该让引擎起不来。
     */
    public record App(AgentEngine engine, SessionStore store, EventBus bus, ApprovalManager approvals,
                      PermissionEngine permission, ToolRegistry registry, QuestionManager questions,
                      SnapshotHook snapshots, Path dataDir, String sessionId,
                      TimingCollector timings,
                      FlushCoordinator flusher, RunLedger ledger, Runnable onClose) {
    }

    public static class Options {
        public String model = CliDefaults.DEF_MOCK_MODEL;
        public boolean modelSet;
        public String smallModel;               // small_model 的模型 id（摘要/压缩）
        public ModelLimit smallLimit;
        public Path dir;
        public String session;
        /**
         * 未显式给 {@code session} 时，装配层是否就地新建一条会话并挂上（CLI run/REPL=true，
         * serve=false）。默认 true：让一次性命令与交互 REPL 保持"装配完就能跑"的既有手感。
         */
        public boolean autoSession = true;
        public boolean thinking;
        public boolean plan;
        public boolean yolo = true;
        public int turns = 0;
        public String provider = CliDefaults.DEF_PROVIDER;       // auto|mock|openai|anthropic|<harness.json 里的 provider id>
        public String config;                                    // --config 指定 harness.json
        public String baseUrl;
        public String apiKey;
        public boolean memoryOnly;              // --mem 用内存 store
        public boolean noSnapshot;
        public LlmClient scriptedClient;        // bench 注入
    }

    /**
     * 模型限额兜底表：harness.json 里该模型未声明 limit 时按名字猜。[详细设计 §3.3]
     */
    static final class ModelLimits {
        static dev.harnessj.schema.ModelLimit of(String model) {
            String m = model == null ? "" : model.toLowerCase();
            if (m.startsWith("claude")) return new dev.harnessj.schema.ModelLimit(CliDefaults.DEF_LIMIT_CLAUDE_CONTEXT, 0, CliDefaults.DEF_LIMIT_CLAUDE_OUTPUT);
            if (m.startsWith("gpt-4.1") || m.startsWith("o3"))
                return new dev.harnessj.schema.ModelLimit(CliDefaults.DEF_LIMIT_GPT_CONTEXT, 0, CliDefaults.DEF_LIMIT_GPT_OUTPUT);
            if (m.startsWith("deepseek")) return new dev.harnessj.schema.ModelLimit(CliDefaults.DEF_LIMIT_DEEPSEEK_CONTEXT, 0, CliDefaults.DEF_LIMIT_DEEPSEEK_OUTPUT);
            return new dev.harnessj.schema.ModelLimit(CliDefaults.DEF_LIMIT_DEFAULT_CONTEXT, 0, CliDefaults.DEF_LIMIT_DEFAULT_OUTPUT);
        }
    }
}
