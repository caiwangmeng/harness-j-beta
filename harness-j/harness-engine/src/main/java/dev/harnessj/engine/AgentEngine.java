package dev.harnessj.engine;

import dev.harnessj.agent.Agent;
import dev.harnessj.agent.AgentRunner;
import dev.harnessj.common.ContextDefaults;
import dev.harnessj.common.EngineDefaults;
import dev.harnessj.common.InjectionEvent;
import dev.harnessj.common.PermissionDefaults;
import dev.harnessj.common.StoreDefaults;
import dev.harnessj.common.prompts.EnginePrompts;
import dev.harnessj.context.*;
import dev.harnessj.ctx.Ctx;
import dev.harnessj.ctx.Span;
import dev.harnessj.event.EventBus;
import dev.harnessj.event.Events;
import dev.harnessj.log.Log;
import dev.harnessj.log.Logs;
import dev.harnessj.llm.LlmClient;
import dev.harnessj.llm.LlmException;
import dev.harnessj.permission.*;
import dev.harnessj.schema.*;
import dev.harnessj.snapshot.SnapshotHook;
import dev.harnessj.store.Session;
import dev.harnessj.store.SessionStore;
import dev.harnessj.store.Task;
import dev.harnessj.tool.BaseTool;
import dev.harnessj.tool.ToolOutput;
import dev.harnessj.tool.ToolRegistry;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 核心引擎：一个无限循环（ReAct）+ 事件驱动拦截器。[JC F-01][详细设计 §2][OC session/prompt.ts:1081]
 *
 * <p>实现要点全部对齐设计文档：持久化优先（每轮从 store 重载）、三重退出条件、任务队列优先处理、
 * Thinking 小黑屋双阶段、Fork-Join 并行工具（只读并发/涉写串行）、溢出三触发、steps 软着陆、
 * Recovery 救援、Reminders 防死循环 + doom_loop 前置审批、中断孤儿清理、快照 track/退出 prune。
 */
public final class AgentEngine implements AgentRunner {

    private final LlmClient llm;
    private final ToolRegistry registry;
    private final SessionStore store;
    private final PermissionEngine permission;
    private final ApprovalManager approvals;
    private final PromptComposer composer;
    private static final Log log = Logs.get(AgentEngine.class);
    /** 压缩专线：级别可单独调（HARNESS_LOG=dev.harnessj.compaction=debug）。 */
    private static final Log clog = Logs.get("dev.harnessj.compaction");

    /**
     * {@link ToolOutput#metadata()} 里携带「引擎尾注」的键。
     *
     * <p>走 metadata 而不是给 ToolOutput 加 record 分量：后者会波及全工程所有构造点，
     * 而 metadata 已有 {@code skipTruncate}/{@code tail} 等 flag 先例。
     * 值非空 ⇒ 该文案由 {@code Recovery} 产出，落库时与工具原文<b>分列</b>成独立 part
     * （{@code origin=ENGINE}），不再字符串拼进工具输出尾巴。
     */
    static final String HINT_KEY = "engineHint";

    /**
     * 标记「这条 observation 的正文<b>整段</b>是引擎写的」—— doom-loop 拦停、权限拒绝、人工拒绝
     * 都是引擎自己造的文本经工具结果通道回灌，工具从未真的执行过。
     *
     * <p>不打标就会落进 {@code origin=TOOL}，等于把引擎指令标记成"不可信工具数据"：
     * 与本次要治的病灶同源（来源信息在写入那一刻被丢弃），而且方向更糟——
     * 下游按 TOOL 处理会对引擎自己的话做转义/隔离，反而对真实工具输出放松。
     */
    static final String ENGINE_AUTHORED_KEY = "engineAuthored";

    /** 配合 {@link #ENGINE_AUTHORED_KEY}：记账用的注入种类（稳定枚举，供对账与将来证伪回路）。 */
    static final String INJECTION_KIND_KEY = "injectionKind";

    private final Compactor compactor;
    private final EngineConfig config;
    private final EventBus bus;
    private final SnapshotHook snapshots;
    private final SummaryCompactor.CompactionService compactionService;
    /** 动态 Tokenizer 累计态 + per-session 窗口回落：两个缓存都在 Gauge 内（拆分第四步）。
     *  子引擎必须复用同一实例，否则父会话的窗口回落/密度采样对子会话失效——见 {@link WindowGauge} 类注释。 */
    private final WindowGauge gauge;
    /** 压缩簇（拆分第六步）：入队去重 + 执行前复测 + 摘要轨。持有引擎回调，故在构造末尾建。 */
    private final CompactionCoordinator compactions;

    public AgentEngine(LlmClient llm, ToolRegistry registry, SessionStore store,
                       PermissionEngine permission, ApprovalManager approvals, EventBus bus,
                       EngineConfig config) {
        this(llm, registry, store, permission, approvals, bus, config, SnapshotHook.noop(), null);
    }

    public AgentEngine(LlmClient llm, ToolRegistry registry, SessionStore store,
                       PermissionEngine permission, ApprovalManager approvals, EventBus bus,
                       EngineConfig config, SnapshotHook snapshots,
                       SummaryCompactor.CompactionService compactionService) {
        this(llm, registry, store, permission, approvals, bus, config, snapshots, compactionService, null);
    }

    /**
     * 子引擎装配入口（{@link #runSubagent} 专用）：把父引擎的 {@link WindowGauge} 传下来共享。
     *
     * <p>{@code sharedGauge} 为 null 即全新实例（对外构造器的路径，每次装配一个）。
     * 不共享会静默丢两件事：provider 报溢出后的窗口回落（CTX-04）与动态密度采样，
     * 二者都靠"同会话跨 run/跨父子会话连续"才有意义。
     */
    private AgentEngine(LlmClient llm, ToolRegistry registry, SessionStore store,
                        PermissionEngine permission, ApprovalManager approvals, EventBus bus,
                        EngineConfig config, SnapshotHook snapshots,
                        SummaryCompactor.CompactionService compactionService, WindowGauge sharedGauge) {
        this.llm = llm;
        this.registry = registry;
        this.store = store;
        this.permission = permission;
        this.approvals = approvals;
        this.composer = new PromptComposer();
        this.compactor = Compactor.defaults();
        this.bus = bus;
        this.config = config;
        this.snapshots = snapshots;
        this.compactionService = compactionService;
        this.gauge = sharedGauge != null ? sharedGauge : new WindowGauge(store, bus, config);
        // 压缩簇（拆分第六步）。Hooks 用 lambda 反向注入而非把 this 传进去：
        // Coordinator 只该拿到"复测要用的视图 + 可见工具 + 派发子任务 + 注入记账"这四项能力，
        // 拿到引擎引用就等于允许它回头调用任何东西（§D6 依赖方向约束的实质）。
        this.compactions = new CompactionCoordinator(store, bus, this.gauge, config, compactionService,
                new CompactionCoordinator.Hooks() {
                    @Override
                    public List<Message> view(String sessionId) {
                        return buildHistoryView(sessionId, false);   // 纯读：复测不该多发 ViewShaped
                    }

                    @Override
                    public List<ToolDefinition> visibleTools() {
                        return AgentEngine.this.visibleTools();
                    }

                    @Override
                    public void runSubtask(Ctx ctx, String sessionId, Task.Subtask st) throws Exception {
                        Agent sub = Agent.subagent(config.model());
                        String report = runSubagent(ctx, sub, st.prompt(), workDirOf(sessionId), sessionId);
                        // 子智能体报告不是真人说的话，标 SUBAGENT（同样不该占"真人轮"名额）
                        store.appendMessage(sessionId, Message.engineUser(Ids.next(),
                                String.format(EnginePrompts.TASK_REPORT_WRAP, st.taskId(), report),
                                Part.Origin.SUBAGENT));
                    }

                    @Override
                    public void recordInjection(String sessionId, int turn, String kind, String tool,
                                                String messageId, String text) {
                        AgentEngine.this.recordInjection(sessionId, turn, kind, tool, messageId, text);
                    }
                });
    }


    // ------------------------------------------------------------------
    //  public entry
    // ------------------------------------------------------------------


    /**
     * 该 assistant 回合是否算「模型自己把话讲完了」（终态）。
     *
     * <p>旧判据是 {@code FINISH_STOP.equals(finishReason)}，而 FINISH_STOP 本身由
     * 「本步有没有出工具」推导 —— 判据自证，只要模型把动作写进叙述而没发出 tool_use，
     * run 就就地静默终止（实测 7 次，全部表现为「冒号收尾 + 用户手动发继续」）。
     *
     * <p>现在按收口来源分档，且<b>必须用白名单</b>：{@code tool-calls} 属于"还要继续"而非终态
     * —— 它的 observation 写库后 {@code hasUnresolvedTools()} 即为 false，若误判成终态，
     * 三重退出条件就会在第一步执行完工具时 break，工具结果永远喂不回模型（整个循环报废）。
     * <ul>
     *   <li>终态可退出：{@code stop}（end_turn/网关方言）、{@code refusal}（安全拒绝——
     *       重试还是拒绝，纯烧钱，故算终态）。</li>
     *   <li>非终态：{@code tool-calls}、{@code length}（max_tokens 触顶）、
     *       {@code stream-truncated}（SSE 掐流）、{@code null}（空壳/崩溃残留）。</li>
     *   <li>未知取值（如 mock 自定义串）非终态，与旧判据 {@code equals(FINISH_STOP)} 行为一致。</li>
     * </ul>
     */
    /**
     * 谓词本体已搬至 {@link TurnDecider}（拆分第五步）。这里保留同名薄委托只为让既有调用点
     * 与 {@code ProviderSeamE2ETest} 的注释指称继续成立，<b>不复制判据</b>：
     * 影子期比的是"分支组合"（三重条件的合取、截断/溢出的优先级），不是单个谓词——
     * 把谓词抄两份迟早分叉，那才是真正的风险（§D2 不留同名残留的原则同样适用）。
     */
    private static boolean isFinishedText(Message m) {
        return TurnDecider.isFinishedText(m);
    }

    /** 该收口是否「外力截断」——需要补发而非收工的那一类。实现见 {@link TurnDecider}。 */
    private static boolean isTruncatedFinish(String f) {
        return TurnDecider.isTruncatedFinish(f);
    }

    /**
     * S5a 影子对比留痕（拆分评估 §D4 第 5 步）。只在<b>真不一致</b>时打 WARN，正常轮次一条不发
     * —— 否则每轮一条会把日志刷没（本会话单 run 就有 67 步）。
     *
     * <p>刻意<b>不新增事件类型</b>：影子是脚手架，S5b 删内联链后它就该一起消失，
     * 为一个临时机制开公开事件契约（前端要长期挂 handler、且进 event 表成为回放数据）不划算。
     *
     * <p>观测失败绝不影响判定（含 Error）：这是全工程一致的原则 —— 机制自身把主循环打断，
     * 比它想防的 bug 更糟。
     */
    private static void drift(String sessionId, int turn, String shadowKey, String authority) {
        try {
            if (shadowKey.equals(authority)) return;
            log.session(sessionId).with("turn", turn)
                    .warn("决策漂移 shadow={} authority={}（影子期以 authority 为准；drift 非 0 不得删内联链）",
                            shadowKey, authority);
        } catch (Throwable ignore) {
        }
    }

    /** verdict → 可比较的稳定字符串。 */
    private static String verdictKey(TurnDecider.Verdict v) {
        if (v instanceof TurnDecider.Verdict.Break b) return "Break:" + b.stopReason();
        if (v instanceof TurnDecider.Verdict.DrainTasks) return "DrainTasks";
        if (v instanceof TurnDecider.Verdict.TruncationGaveUp g) return "TruncationGaveUp:" + g.finish();
        if (v instanceof TurnDecider.Verdict.ResumeTruncated) return "ResumeTruncated";
        if (v instanceof TurnDecider.Verdict.CompactFirst) return "CompactFirst";
        if (v instanceof TurnDecider.Verdict.RunTurnAnyway) return "RunTurnAnyway";
        return "RunTurn";
    }


    // ------------------------------------------------------------------
    //  main loop
    // ------------------------------------------------------------------


    // ------------------------------------------------------------------
    //  one LLM round: stream → parts → tools
    // ------------------------------------------------------------------


    // ------------------------------------------------------------------
    //  tool execution (Fork-Join)
    // ------------------------------------------------------------------


    public RunResult run(Ctx ctx, String sessionId, String userText) {
        return run(ctx, sessionId, userText, null);
    }

    /**
     * @param thinkingOverride 运行期覆盖慢思考开关（null = 沿用 EngineConfig 装配值）。
     *                         页面按钮走这条，避免改动共享装配。
     */
    public RunResult run(Ctx ctx, String sessionId, String userText, Boolean thinkingOverride) {
        if (userText != null && !userText.isBlank()) {
            store.appendMessage(sessionId, Message.user(Ids.next(), userText));
            autoTitleFromFirstMessage(sessionId, userText);
        }
        Path wd = workDirOf(sessionId);
        log.session(sessionId).info("run start model={} workdir={} contextLimit={} maxTurns={} plan={} "
                        + "continueOnDeny={} compaction[{}]", config.model(), wd, config.limit().context(),
                config.maxTurns(), config.planMode(), config.continueLoopOnDeny(),
                config.compaction().describe(config.limit()));
        bus.publish(new Events.RunStarted(sessionId, wd.toString(), userText));
        Ctx runCtx = Span.start(ctx, "Agent.Run");
        Span root = runCtx.get(Ctx.SPAN_KEY, Span.class);
        if (root != null) {
            root.attribute("session", sessionId);
            root.attribute("workdir", wd.toString());
            if (thinkingOverride != null) root.attribute("thinking", String.valueOf(thinkingOverride));
        }
        // RunDone 是页面脱离「运行中」的唯一信号，而它原本只在 loop() 的正常尾部发布：
        // 一旦收尾链路自身再抛（实测是 Error 逃逸），页面就永远收不到结束，
        // 只能靠刷新走 /api/status 纠偏。这里做最后一道兜底，保证「要么正常发、要么补发」。
        boolean donePublished = false;
        try {
            RunResult r = loop(runCtx, sessionId, thinkingOverride, new RunState());
            donePublished = true;
            return r;
        } catch (Throwable t) {
            if (!donePublished) {
                String why = EngineDefaults.DEF_STOP_ERROR_PREFIX + t;
                log.session(sessionId).error(t, "run 收尾链路异常，补发 RunDone 以免页面卡死");
                bus.publish(new Events.ErrorOccurred(sessionId, "run", t
                        + (t.getCause() != null ? " ← " + t.getCause() : "")));
                bus.publish(new Events.RunDone(sessionId, why, 0, 0d, 0L, 0L, null));
            }
            // 不静默：把原始异常交回入口层记账（serve 侧已改为 catch Throwable）。
            if (t instanceof Error err) throw err;
            if (t instanceof RuntimeException re) throw re;
            throw new IllegalStateException(t);
        } finally {
            if (root != null) root.end();
        }
    }

    /**
     * 会话工作目录：优先取会话落库的 workDir（用户可在页面反复指定），缺省回落装配值。
     */
    private Path workDirOf(String sessionId) {
        return store.session(sessionId)
                .map(Session::workDir)
                .filter(w -> w != null && !w.isBlank())
                .map(Path::of)
                .orElseGet(config::workDir);
    }

    /**
     * 第一句会话建立后，用首条用户消息给会话命名（仅当仍是默认名，用户改名后不再覆盖）。
     */
    private void autoTitleFromFirstMessage(String sessionId, String userText) {
        store.session(sessionId).ifPresent(s -> {
            if (!StoreDefaults.DEF_SESSION_TITLE.equals(s.title())) return;
            String derived = EngineSupport.derivedTitle(userText);
            if (!derived.isEmpty()) store.setTitle(sessionId, derived);
        });
    }


    @Override
    public String runSubagent(Ctx ctx, Agent sub, String taskPrompt, Path workDir, String parentSessionId) {
        // 全新上下文、物理隔离；只读工具沙箱 + 受限轮数 + 关闭慢思考。[JC F-09]
        String sid = EngineDefaults.DEF_SUB_SESSION_PREFIX + Ids.next();
        store.create(sid, workDir.toString(), sub.model() != null ? sub.model() : config.model());
        // 父子绑定必须在子会话开跑之前广播：横切采集器靠它把子会话的工具耗时与人工挂起归并到
        // 父会话的桶里。晚一步（比如等子会话里第一次工具调用）就会漏掉子会话内先发生的审批 ——
        // 审批发生在 tool.execute 之前，那一刻映射还没建立，等待就被记成了工具耗时。
        bus.publish(new Events.SubagentStarted(parentSessionId, sid, taskPrompt));
        EngineConfig subCfg = new EngineConfig(sub.model() != null ? sub.model() : config.model(), config.limit(),
                workDir, sub.enableThinking(), sub.planMode(), sub.maxTurns(), config.approvalTimeoutMs(), false,
                config.compaction());   // 压缩策略继承父会话
        AgentEngine subEngine = new AgentEngine(llm, subRegistry(), store, derivePermission(),
                approvals, bus, subCfg, SnapshotHook.noop(), null, gauge);
        // 父子计量"独立"但缓存"同源"：下面两个分量都是父 config 的同一引用，故 Gauge 内按父 config
        // 算 limit/watermark 与按子 config 算完全等价（子只在 model/thinking/maxTurns 上不同，Gauge 不读它们）。
        try {
            subEngine.run(ctx, sid, taskPrompt);
        } finally {
            // 子会话的计量缓存必须回收（拆分评估 §D1③）：sub-* 会话全工程没有删除路径，
            // 不清就是每次 task 调用永久留下 ratio + limit 两条泄漏。
            // 这里能用 finally 是因为"子会话生命周期 == 本次子 run"这一等式成立；
            // 父会话不适用（跨 run 复用），其清理只挂在会话删除上 —— 别照抄。
            gauge.evict(sid);
        }
        // 子智能体的模型用量回计父会话（token 是 API 回传的真实消耗，父会话计量保持单调增）。
        store.session(sid).ifPresent(sm -> {
            if (parentSessionId != null && !parentSessionId.equals(sid)) {
                store.addUsage(parentSessionId, sm.totalCost(), sm.inputTokens(), sm.cacheRead(),
                        sm.cacheWrite(), sm.outputTokens());
            }
        });
        // 取子会话最后一个 assistant 的 text 作浓缩报告。[OC task.ts:199]
        List<Message> hist = store.messages(sid);
        for (int i = hist.size() - 1; i >= 0; i--) {
            if (hist.get(i).role() == Message.Role.ASSISTANT && !hist.get(i).text().isBlank()) {
                return hist.get(i).text();
            }
        }
        return EnginePrompts.SUB_NO_OUTPUT;
    }

    private RunResult loop(Ctx ctx, String sessionId, Boolean thinkingOverride, RunState rs) {
        ReminderInjector reminders = new ReminderInjector();
        final boolean thinkOn = thinkingOverride != null ? thinkingOverride : config.enableThinking();
        int turn = 0;
        String stopReason = EngineDefaults.DEF_STOP_NATURAL;
        try {
            while (true) {
                ctx.checkCancelled();
                if (turn >= EngineDefaults.DEF_SAFETY_TURN_CAP) {
                    stopReason = EngineDefaults.DEF_STOP_SAFETY_CAP;
                    break;
                }
                List<Message> history = buildHistory(sessionId);
                Message lastAssistant = HistoryView.last(history, Message.Role.ASSISTANT);
                Message lastUser = HistoryView.lastNonObservation(history, Message.Role.USER);

                // 任务队列优先（compaction/subtask 是持久化任务消息）。[OC prompt.ts:1144]
                List<Task> tasks = store.peekTasks(sessionId);
                if (!tasks.isEmpty()) {
                    handleTasks(ctx, sessionId, tasks);
                    continue;
                }

                // ===== S5a 影子判定（拆分评估 §D4 第 5 步）=====
                // 放在任务分支<b>之后</b>：此刻 tasks 必为空，可直接复用（少一次 peekTasks 的 DB 读）。
                // overWatermark 传 false：预检快照要到截断分支之后才算（且带 logOverflowCheck 副作用，
                // 位置不能挪）。这不影响本步的比较面 —— CompactFirst / RunTurn 都不 break。
                // 权威仍是内联链。本步按约定<b>只覆盖退出判定这一条路径</b>（§D4），比较维度取
                // "Decider 是否判 Break" vs "内联三重条件是否命中"，<b>双向</b>都测：
                // 只在一边比会漏掉"Decider 误判退出"这个更危险的方向（该继续时 break 掉，工具结果永不喂回）。
                // 不比 TruncationGaveUp：内联链此刻还没算截断分支，比了必假阳性。
                //
                // ⚠ S5b 切换时的坑（实测样本里真出现过 1 次 TruncationGaveUp:length）：
                // TruncationGaveUp 在真实 loop 里<b>是要 break 的</b>（按截断终止），但它不是 Break 的
                // 实例 —— 届时比较/分派必须按"是否终止本轮"归类，不能简单 instanceof Break，
                // 否则"截断补发到顶"会被当成继续跑，一路烧到 safety_cap。
                boolean innerNatural = lastAssistant != null && !lastAssistant.hasUnresolvedTools()
                        && (lastUser == null || lastAssistant.id().compareTo(lastUser.id()) > 0)
                        && isFinishedText(lastAssistant);
                TurnDecider.Verdict shadow = TurnDecider.decide(new TurnDecider.RoundFacts(
                        turn, false, lastAssistant, lastUser,
                        rs.lastFinish != null ? rs.lastFinish
                                : (lastAssistant == null ? null : lastAssistant.finishReason()),
                        rs.truncationResumes, false, config.compaction().auto()));
                if (innerNatural != (shadow instanceof TurnDecider.Verdict.Break)) {
                    drift(sessionId, turn, verdictKey(shadow), innerNatural ? "Break:natural" : "不退出");
                }
                // ===== 影子判定结束，以下全部是既有内联链（S5b 才删）=====

                // 三重退出条件。[OC prompt.ts:1111-1130]
                if (innerNatural) {
                    stopReason = EngineDefaults.DEF_STOP_NATURAL;
                    break;
                }

                // 外力截断（length / stream-truncated）：isFinishedText 判 false，于是上面那道闸口
                // 拦不住 —— 不加控制就会一路 turn++ 重发整个请求直到 safety_cap。
                // 这里做有界补发（SE-1 的核心）：截断确实该续（内容没写完），但每次补发都是一整个
                // 请求（本机 max_tokens 上限 32000），必须封顶。
                //
                // 判据取 rs.lastFinish（streamOnce 每步亲写）而非 lastAssistant：后者来自视图，
                // 而 HistoryFlattener:75 会丢掉"无 tool + 空文本 + 无 reasoning"的空壳 assistant。
                // 实测过两种打穿：① 首步即零输出掐流 → lastAssistant=null → 分支整个跳过；
                // ② 空壳被丢后露出更早那条 tool-calls → 判据为非截断 → 同样跳过。
                // 两者的后果都是 truncationResumes 永不增长、一路重发到 safety_cap(实测 5000 次)。
                String effFinish = rs.lastFinish != null ? rs.lastFinish
                        : (lastAssistant == null ? null : lastAssistant.finishReason());
                if (isTruncatedFinish(effFinish)) {
                    if (rs.truncationResumes >= EngineDefaults.DEF_TRUNCATION_RESUME_LIMIT) {
                        stopReason = EngineDefaults.DEF_STOP_TRUNCATED_PREFIX + effFinish;
                        clog.session(sessionId).with("turn", turn)
                                .warn("截断收口但补发已达上限，按截断终止 finish={} 已补发={} 次",
                                        effFinish, rs.truncationResumes);
                        store.appendEvent(sessionId, "truncation_giveup",
                                EngineSupport.obj("turn", turn, "finish", effFinish,
                                        "resumes", rs.truncationResumes));
                        break;
                    }
                    rs.truncationResumes++;
                    clog.session(sessionId).with("turn", turn)
                            .warn("检测到截断收口，自动补发续写（第 {}/{} 次）finish={}",
                                    rs.truncationResumes, EngineDefaults.DEF_TRUNCATION_RESUME_LIMIT,
                                    effFinish);
                    store.appendEvent(sessionId, "truncation_resume",
                            EngineSupport.obj("turn", turn, "finish", effFinish,
                                    "attempt", rs.truncationResumes));
                    // 不 break：落到下面的真实轮次，重发请求让模型接着把没写完的写完。
                }

                // 溢出预检（发送前）：判定与观测同源（CTX-01/18）——锚点走 usageAnchor（与观测侧同规则），
                // 无实测锚点时整段（含 tools）按密度估并收紧余量，不再"usage 缺失即哑火"。
                // 增量与真实 body 同源：在规范化视图上计量（已 prune 的旧 observation 按占位符计）。
                List<Message> preBody = HistoryView.normalize(history);
                Message anchor = HistoryView.anchorOf(preBody);
                long deltaChars = anchor == null
                        ? PromptSizer.measure(preBody, visibleTools()).total()
                        : PromptSizer.deltaSince(preBody, anchor);
                ContextMeter.Snapshot snap = ContextMeter.measure(anchor == null ? null : anchor.usage(),
                        deltaChars, gauge.ratio(sessionId), gauge.limit(sessionId), config.compaction().reservedTokens(),
                        config.compaction().threshold(), preBody.size());
                if (snap.overWatermark()) {
                    gauge.logOverflowCheck(sessionId, snap, turn);
                    if (!config.compaction().auto()) {
                        // auto=false：不自动压缩，交给下面的真实轮次（Provider 会以 ContextOverflow 明示）。
                        if (!rs.autoOffWarned) {
                            rs.autoOffWarned = true;
                            clog.session(sessionId).with("turn", turn)
                                    .warn("已触线但 compaction.auto=false，跳过自动压缩（可手动 /compact）"
                                                    + " estimated={} watermark={}",
                                            snap.guarded(), snap.watermark());
                            bus.publish(new Events.ErrorOccurred(sessionId, "compaction",
                                    "上下文已溢出但 compaction.auto=false：可用 /compact 手动压缩"));
                            store.appendEvent(sessionId, "compaction_skip",
                                    EngineSupport.obj("reason", "auto_off", "turn", turn, "watermark", snap.watermark()));
                        }
                    } else {
                        triggerCompaction(ctx, sessionId, "pre_check", true, false,
                                anchor == null ? null : anchor.usage(), deltaChars, rs);
                        continue;
                    }
                }

                // 走到这里才是一次真实 LLM 轮次（任务/退出/溢出分支已 continue，不计数）。
                turn++;
                rs.turn = turn;
                store.addTurns(sessionId, 1);   // 轮次落库（服务端真源累加，页面刷新后仍可见）
                Ctx turnCtx = Span.start(ctx, "Turn-" + turn);
                Span ts = turnCtx.get(Ctx.SPAN_KEY, Span.class);
                if (ts != null) ts.attribute("context_message_count", history.size());

                // steps 软着陆：到最后一步强制小黑屋（无工具，只准文本）。[OC max-steps.ts]
                boolean lastStep = config.maxTurns() > 0 && turn == config.maxTurns();
                bus.publish(new Events.TurnStarted(sessionId, turn, history.size()));

                Message assistant = store.appendMessage(sessionId, Message.assistant(Ids.next()));

                boolean hadCalls = false;
                try {
                    // Phase 1 慢思考（无工具小黑屋）。[JC F-02]
                    if (thinkOn && !lastStep) {
                        streamOnce(turnCtx, sessionId, assistant, List.of(), reminders, true, rs);
                        // Phase1 触线：本轮作废，回循环顶先压缩，避免 Phase2 再发超大 body（CTX-03）。
                        if (rs.compactionAbort) {
                            rs.compactionAbort = false;
                            if (ts != null) ts.end();
                            continue;
                        }
                    }
                    // Phase 2 行动。
                    List<ToolDefinition> tools = lastStep ? List.of() : visibleTools();
                    hadCalls = streamOnce(turnCtx, sessionId, assistant, tools, reminders, false, rs);
                } catch (LlmException.ContextOverflowError coe) {
                    // provider 报的溢出 → 压缩路径（CTX-02）：永不重试原 body；压缩后重试一次，超限显式失败。
                    if (ts != null) ts.end();
                    if (config.compaction().auto() && rs.overflowRecoveries < EngineDefaults.DEF_OVERFLOW_RECOVERY_LIMIT) {
                        rs.overflowRecoveries++;
                        gauge.onProviderOverflow(sessionId);
                        clog.session(sessionId).with("turn", turn)
                                .warn("provider 报上下文溢出，转压缩路径 recovery={}", rs.overflowRecoveries);
                        triggerCompaction(ctx, sessionId, "provider_413", true, true, gauge.lastMeasuredUsage(sessionId), 0L, rs);
                        continue;
                    }
                    throw coe;
                }
                if (ts != null) ts.end();

                if (rs.blocked) {
                    stopReason = EngineDefaults.DEF_STOP_BLOCKED;
                    break;
                }
                if (!hadCalls) {
                    // 纯观测：模型自己 end_turn 交卷、但正文只是一句计划（「让我看一下 X。」）
                    // 的形状，先只留痕，不改控制流、不注入、不补发。见 detectPrematureStop 注释。
                    detectPrematureStop(sessionId, turn, lastStep, rs);
                    // 不立即 break：回到循环顶部重新判定。若用户在本次运行期间注入了新消息
                    // （lastUser 新于 lastAssistant），三重退出条件不满足 → 自然进入下一轮响应之，
                    // 实现运行中转向（steering）。无新消息则正常退出。[OC prompt.ts 每轮重载的红利]
                    stopReason = lastStep ? EngineDefaults.DEF_STOP_MAX_TURNS : EngineDefaults.DEF_STOP_NATURAL;
                    continue;
                }
            }
        } catch (Ctx.CancelledException e) {
            stopReason = EngineDefaults.DEF_STOP_CANCELLED_PREFIX + e.getMessage();
        } catch (LlmException e) {
            stopReason = EngineDefaults.DEF_STOP_LLM_ERROR_PREFIX + e.getMessage();
            bus.publish(new Events.ErrorOccurred(sessionId, "loop", e.getMessage()));
        } catch (Exception e) {
            stopReason = EngineDefaults.DEF_STOP_ERROR_PREFIX + e;
            bus.publish(new Events.ErrorOccurred(sessionId, "loop", String.valueOf(e)));
        } catch (Throwable t) {
            // Error 也必须收尾。实测：运行中重编译覆盖 fat jar → RetryPolicy.retryable 首次加载
            // LlmException$AuthError 抛 NoClassDefFoundError，从 loop() 穿出后既落不进
            // catch(Exception)，也让下面的 RunDone 永远发不出去：日志没有「■ 结束」、页面卡在
            // 「运行中」、前端收不到任何原因——静默暴死。
            // 更糟的是崩溃点本身在错误处理路径上，真实的 LLM 报错会被二次吞掉，所以这里必须留痕。
            stopReason = EngineDefaults.DEF_STOP_ERROR_PREFIX + t;
            log.session(sessionId).error(t, "loop 因 JVM 级错误中断（Error 逃逸原 catch(Exception)）");
            bus.publish(new Events.ErrorOccurred(sessionId, "loop", t
                    + (t.getCause() != null ? " ← " + t.getCause() : "")));
        }
        // 循环退出后 prune（机械剪枝轨，免费常态化）。[OC prompt.ts:1337]
        if (compactionService != null && config.compaction().prune()) {
            try {
                // prune 保护区走 usable 比例（与摘要/视图轨同基数），跳过最近 N 轮与视图轨对齐（P1-3/4）。
                SummaryCompactor.prune(store, sessionId, config.compaction().pruneProtect(gauge.limit(sessionId)),
                        config.compaction().viewProtectTurns());
            } catch (Exception e) {
                clog.session(sessionId).warn(e, "prune 轨失败（不影响主流程）");
            }
        }
        RunResult r = summarize(store.session(sessionId).orElse(null), turn, stopReason);
        bus.publish(new Events.RunDone(sessionId, r.stopReason(), r.turns(), r.totalCost(),
                r.inputTokens(), r.outputTokens(), null));
        return r;
    }

    // ------------------------------------------------------------------
    //  helpers
    // ------------------------------------------------------------------

    private boolean streamOnce(Ctx ctx, String sessionId, Message assistant,
                               List<ToolDefinition> tools, ReminderInjector reminders, boolean thinking,
                               RunState rs) throws LlmException {
        List<Message> history = buildHistory(sessionId);
        // 与 provider body 同源：先规范化（prune 占位/孤儿剔除/中断合成——与两个 Provider 内部
        // 再跑一遍等价，此步幂等），再计量与发送。分母若按未规范化的全文计，prune 过的长会话
        // 会系统性虚大 → ratio 被压向钳制下限 → 增量漏判（危险方向）。
        List<Message> body = HistoryView.normalize(history);
        PromptSizer.Budget budget = PromptSizer.measure(body, tools);
        gauge.publishBudget(sessionId, budget, body.size(), gauge.ratio(sessionId));
        // 上下文快照（发请求前）：锚点=最后一条带实测 usage 的 assistant，其后新增按动态密度补齐；
        // 没有任何实测基线（首轮/恢复未跑过）则整段 body 按密度估，快照标 estimated 供页面打「~」。
        Message anchor = HistoryView.anchorOf(body);
        gauge.emit(ctx, sessionId, "pre_request", rs.turn, anchor == null ? null : anchor.usage(),
                anchor == null ? budget.total() : PromptSizer.deltaSince(body, anchor), body.size());
        List<Call> calls = new ArrayList<>();
        // provider 报的收口原值（P0-1B）。null=该 provider 没发 Finish 事件（如 mock 脚本缺尾），
        // 此时回落"有没有工具"的老判据，行为与改动前逐字节等价。
        String[] providerFinish = {null};
        StringBuilder textBuf = new StringBuilder();
        StringBuilder reasonBuf = new StringBuilder();
        List<Part> newParts = new ArrayList<>();
        Map<String, StringBuilder> argAcc = new HashMap<>();   // ToolInputDelta 分片缓冲 [OC processor.ts:320]
        Map<String, String> nameAcc = new HashMap<>();
        AtomicBoolean needsCompaction = new AtomicBoolean();
        AtomicReference<Message.Usage> usageRef = new AtomicReference<>();

        // 快照预捕获：流开始前 track（防工具先于捕获改动被漏）。[OC processor.ts:99-102]
        // forSession：会话可能已通过页面切过工作目录，快照必须打在「工具真正写文件的目录」上，
        // 否则 revert 还原的是装配级目录，跟本轮改动毫无关系。
        SnapshotHook snap = thinking ? null : snapshots.forSession(sessionId, workDirOf(sessionId));
        String snapHash = snap == null ? null : snap.track(sessionId);

        LlmClient.Request req = new LlmClient.Request(config.model(), body, tools, config.limit(),
                new LlmClient.Request.Options(null, null, null, sessionId));
        llm.stream(ctx, req, event -> {
            ctx.checkCancelled(); // 取消在流期间也生效
            switch (event) {
                case LlmEvent.TextDelta td -> {
                    textBuf.append(td.delta());
                    bus.publish(new Events.TextDelta(sessionId, td.delta()));
                }
                case LlmEvent.ReasoningDelta rd -> {
                    reasonBuf.append(rd.delta());
                    // 标明这段推理是引擎的规划轮，还是模型自带的 thinking（后者不受慢思考开关控制）。
                    bus.publish(new Events.ThinkingDelta(sessionId, rd.delta(), thinking ? "plan" : "model"));
                }
                case LlmEvent.ToolInputStart tis -> {
                    argAcc.put(tis.callId(), new StringBuilder());
                    nameAcc.put(tis.callId(), tis.name());
                    newParts.add(new Part.ToolCallPart(tis.callId(), tis.name(), null,
                            new Part.ToolState.Pending()));
                }
                case LlmEvent.ToolInputDelta tid ->
                        argAcc.computeIfAbsent(tid.callId(), k -> new StringBuilder()).append(tid.fragment());
                case LlmEvent.ToolCallReady tcr -> {
                    StringBuilder acc = argAcc.get(tcr.callId());
                    String args = tcr.argumentsJson() != null && !tcr.argumentsJson().isBlank()
                            ? tcr.argumentsJson()
                            : (acc == null ? "{}" : acc.toString());
                    boolean replaced = false;
                    for (int i = 0; i < newParts.size(); i++) {
                        if (newParts.get(i) instanceof Part.ToolCallPart tc
                                && tc.callId().equals(tcr.callId())) {
                            newParts.set(i, new Part.ToolCallPart(tcr.callId(), tcr.name(), args,
                                    new Part.ToolState.Running(System.currentTimeMillis())));
                            replaced = true;
                            break;
                        }
                    }
                    if (!replaced) {
                        newParts.add(new Part.ToolCallPart(tcr.callId(), tcr.name(), args,
                                new Part.ToolState.Running(System.currentTimeMillis())));
                    }
                    calls.add(new Call(tcr.callId(), tcr.name(), args));
                    bus.publish(new Events.ToolCallStarted(sessionId, tcr.callId(), tcr.name(), EngineSupport.preview(args)));
                }
                case LlmEvent.StepFinish sf -> usageRef.set(sf.usage());
                case LlmEvent.Finish f -> {
                    // 收口原值必须留痕：此前这里只读 f.usage()，reason 被整个丢弃，
                    // 于是 length/掐流/半句收口在日志与库里全都长成 natural，无法归因。
                    providerFinish[0] = f.finishReason();
                    if (f.usage() != null) usageRef.set(f.usage());
                    // 流内触发点语义：本轮请求的 prompt 实测值自己贴线 → "已溢出"（overflow=true）。
                    // "P 未过线但下一轮会过"的投影归发送前预检负责（下一轮循环顶必在再发请求前执行，无漏判窗口）。
                    ModelLimit fl = gauge.limit(sessionId);
                    needsCompaction.set(config.compaction().auto() && Overflow.isOverflow(f.usage(),
                            fl, fl.maxOutputTokens(), config.compaction().reservedTokens(),
                            0L, config.compaction().threshold()));
                }
                default -> { /* TextStart/End 等：缓冲即可 */ }
            }
        });

        // 采样（每个 LLM step 一次，粒度=本次请求）：分子=真实 prompt tokens，分母=写进 body 的文本量。
        // 无效样本由估算器内部跳过；有效则落 session meta，重启不回落冷启动。
        gauge.sample(sessionId, budget.total(), usageRef.get());

        // 组装本 assistant 消息 parts（顺序：推理 → 文本 → 工具 → StepFinish 结算）。
        if (!reasonBuf.isEmpty()) newParts.add(0, new Part.Reasoning(reasonBuf.toString(), 0, 0));
        if (!textBuf.isEmpty())
            newParts.add(thinking ? 0 : EngineSupport.countToolPrefix(newParts), new Part.Text(textBuf.toString(), false));
        if (!thinking) newParts.add(new Part.StepFinish(usageRef.get(), snapHash));
        // 关键节点补齐（详细设计 §7.2 的 attr 清单）：快照 hash 与中断标记直接进 trace。
        Span stepSpan = ctx.get(Ctx.SPAN_KEY, Span.class);
        if (stepSpan != null) {
            stepSpan.attribute("snapshot_hash", snapHash == null ? "off" : snapHash);
            stepSpan.attribute("interrupted", ctx.isCancelled());
            if (usageRef.get() != null) stepSpan.attribute("prompt_tokens", usageRef.get().promptTokens());
        }
        // 收口判据（P0-1B）：provider 的话只能精化"没出工具"那一支，永不推翻"出了工具"。
        // 旧写法是 calls.isEmpty() ? FINISH_STOP : FINISH_TOOL_CALLS —— 由引擎自己盖章，
        // 于是 end_turn 的半句话、max_tokens 的截断、SSE 掐流三者同貌，全是 stop。
        String finish;
        if (!calls.isEmpty()) {
            // 实测收到可执行调用：以引擎为准（网关回 end_turn 但确实吐了 tool_use 的方言不罕见）。
            finish = Message.FINISH_TOOL_CALLS;
        } else if (providerFinish[0] != null) {
            finish = providerFinish[0];
        } else {
            finish = Message.FINISH_STOP;   // provider 没发 Finish（mock 脚本缺尾等）→ 保持旧行为
        }
        rs.lastFinish = finish;   // 权威兜底：视图看不见空壳（HistoryFlattener 丢弃）
        // 「提前交卷」观测用的每步自记（当前只读不判，判在 loop 收尾的 !hadCalls 分支）。
        // 三个值都必须在这里取，不能在决策点回读消息对象：withParts 是整段替换，
        // Phase2 不产文本时 Phase1 的计划句已被抹掉（RunState.lastStepTextChars 注释有实测数据）。
        // thinking=true 的那一步同样会写，但 Phase2 必在其后再写一次，决策点读到的是 Phase2 的值。
        rs.lastStepTextChars = textBuf.length();
        rs.lastStepTail = EngineSupport.tail64(textBuf);
        rs.lastStepOutput = usageRef.get() == null ? 0 : usageRef.get().output();
        rs.lastProviderFinish = providerFinish[0];
        if (!calls.isEmpty()) rs.toolSteps++;
        Message done = assistant.withParts(List.copyOf(newParts)).withFinish(finish, usageRef.get());
        store.replaceMessage(sessionId, done);
        // 收口留痕：每步一行结构化事件（成本极低，是"截断/掐流/半句"唯一可回溯的凭据），
        // 但只在异常收口时打 WARN —— 正常 tool-calls 一步一条会把日志刷没。
        recordFinish(sessionId, rs.turn, finish, providerFinish[0], calls.size(),
                usageRef.get() == null ? 0 : usageRef.get().output(), textBuf.length());
        // 上下文快照（本轮实测回传后）：锚点即本次真实 prompt，增量=刚落库这条 assistant 会被回放的部分
        // （推理不回放，故不计）。这一帧是页面在 run 结束后看到的最终占用。
        // provider 没回 usage 时不发帧——pre_request 那帧的整段估算仍是更可信的当前值。
        Message.Usage measured = usageRef.get();
        if (measured != null) {
            gauge.emit(ctx, sessionId, "measured", rs.turn, measured,
                    PromptSizer.messageChars(done), body.size());
        }

        if (thinking) {
            // Phase1 不执行工具，但溢出判定必须在此消费——否则标志被 early return 永久丢弃（CTX-03）。
            if (needsCompaction.get()) {
                triggerCompaction(ctx, sessionId, "stream_finish", true, true, usageRef.get(), 0L, rs);
                rs.compactionAbort = true;   // 本轮作废：循环顶先压缩，Phase2 不再重发超大 body
            }
            return false;
        }

        if (!calls.isEmpty()) {
            executeToolCalls(ctx, sessionId, calls, reminders, rs);
        }
        // 流内溢出：落一个压缩任务，下一轮循环顶部优先处理（三触发点之一）。[OC processor.ts:475]
        if (needsCompaction.get()) {
            triggerCompaction(ctx, sessionId, "stream_finish", true, true, usageRef.get(), 0L, rs);
        }
        return !calls.isEmpty();
    }

    private void executeToolCalls(Ctx ctx, String sessionId, List<Call> calls, ReminderInjector reminders, RunState rs) {
        Path workDir = workDirOf(sessionId);
        List<Message> history = buildHistory(sessionId);
        boolean allReadOnly = calls.stream().allMatch(c -> registry.readOnly(c.name));
        ToolOutput[] results = new ToolOutput[calls.size()];

        if (allReadOnly && calls.size() > 1) {
            // 批次内每条工具线程带会话与序号：并发批次的日志/栈才能归因到这一轮。
            try (ExecutorService ex = Executors.newThreadPerTaskExecutor(
                    Thread.ofVirtual().name("h-tool-" + sessionId + "-", 0).factory())) {
                List<CompletableFuture<Void>> fs = new ArrayList<>();
                for (int i = 0; i < calls.size(); i++) {
                    int idx = i;
                    fs.add(CompletableFuture.runAsync(
                            () -> results[idx] = runOneTool(ctx, sessionId, calls.get(idx), workDir, history, rs), ex));
                }
                CompletableFuture.allOf(fs.toArray(CompletableFuture[]::new)).join();
            }
        } else {
            for (int i = 0; i < calls.size(); i++) {
                results[i] = runOneTool(ctx, sessionId, calls.get(i), workDir, history, rs);
            }
        }
        // 按发出顺序回填 observations（成对连续是 API 硬约束）。[JC 约束3]
        for (int i = 0; i < calls.size(); i++) {
            Call c = calls.get(i);
            ToolOutput out = results[i];
            Message updated = withToolState(sessionId, c, out);
            if (updated != null) store.replaceMessage(sessionId, updated);
            // 引擎的排障提示与工具原文<b>分列</b>落库（origin=ENGINE vs TOOL）：工具原文保持字节级原样，
            // 才谈得上"不可信数据"隔离。hint 为 null 时退化成单 part，与旧行为逐字节等价。
            String engineHint = out.metadata().get(HINT_KEY) instanceof String h && !h.isEmpty() ? h : null;
            boolean engineOnly = Boolean.TRUE.equals(out.metadata().get(ENGINE_AUTHORED_KEY));
            String obsId = Ids.next();
            // 三分：①整段引擎写的（拦停/拒绝）②工具原文+引擎尾注分列 ③纯工具输出
            store.appendMessage(sessionId, engineOnly
                    ? Message.engineObservation(obsId, c.callId(), out.output())
                    : Message.observation(obsId, c.callId(), out.output(), engineHint));
            if (engineOnly) {
                // kind 由产出处指定：把权限拒绝/人工拒绝混记成 doom_stall 会让对账指错原因
                Object k = out.metadata().get(INJECTION_KIND_KEY);
                recordInjection(sessionId, rs.turn, k instanceof String ks ? ks : "engine_text",
                        c.name, obsId, out.output());
            } else if (engineHint != null) {
                recordInjection(sessionId, rs.turn, "recovery", c.name, obsId, engineHint);
            }
            bus.publish(new Events.ToolCallDone(sessionId, c.callId(), c.name, out.isError(), EngineSupport.preview(out.output()), false));
            // 死循环探测：先写结果、后注入提醒。[JC F-15]
            // 必须兜 Throwable：这行在 observation 回填循环里，抛出 Error 会让后续
            // 调用只剩「有 tool_use 无 tool_result」的半截历史（实测曾因此把整轮 run 打断）。
            String warn = null;
            try {
                warn = reminders.record(ReminderInjector.fingerprint(c.name, c.args), out.isError());
            } catch (Throwable t) {
                log.session(sessionId).warn("死循环探测失败（不影响主流程）tool={} : {}", c.name, t.toString());
            }

            if (warn != null) {
                String warnId = Ids.next();
                store.appendMessage(sessionId, Message.engineUser(warnId, warn));
                recordInjection(sessionId, rs.turn, "reminder:doom_loop", c.name, warnId, warn);
                bus.publish(new Events.ReminderInjected(sessionId, warn));
            }
        }
    }

    private ToolOutput runOneTool(Ctx ctx, String sessionId, Call c, Path workDir, List<Message> history, RunState rs) {
        Ctx toolCtx = Span.start(ctx, "Tool.Execute");
        Span sp = toolCtx.get(Ctx.SPAN_KEY, Span.class);
        if (sp != null) {
            sp.attribute("tool", c.name);
            sp.attribute("args", EngineSupport.preview(c.args));
        }
        try {
            // ① 空转拦停：执行前查历史——若同一调用已被证明「同参数 + 同输出」重复到阈值，
            // 就不必再花真执行成本重复它。判据是观测差分而非"动作重复"（详见 DoomTracker）。
            // 出口是 DENY + 回灌反思提示，交还给模型自己纠偏，不再弹人工审批：
            // 人看到"第 3 次要执行 cd *"时和模型一样没有上下文，只能条件反射点掉。
            // 仍可被规则否决：permission 里写 "doom_loop":"ask" 可恢复人工确认。
                int stalled = rs.doom.repeats(c.name, c.args);
                if (stalled >= DoomTracker.REPEAT_LIMIT) {
                    // 缺省即时拦停，不问人。只有 harness.json 显式写了 "doom_loop" 规则才改变行为：
                    // ask → 弹人工确认；allow → 完全不拦（模型爱刷几遍刷几遍）。
                    // 刻意不走 decide()：YOLO 底色 "*/*"→ALLOW 会把缺省短路成"永不拦停"。
                    Rule.Action cfg = permission.explicitAction("doom_loop", c.name)
                            .orElse(Rule.Action.DENY);
                    if (cfg == Rule.Action.ALLOW) {
                        // warn 而非 debug：防护被整体关掉时**必须**可见。
                        // 实测教训：grant_row 里一条 `doom_loop|*`（当年审批点"总是允许"落的）
                        // 让拦停长期一次都没生效，而同一条防死循环提醒每轮重复注入到第 6 次以上，
                        // 日志里却一条线索都没有（debug 级默认不输出）——机制静默空转，无人察觉。
                        int bypassed = rs.doomBypassed.incrementAndGet();
                        if (bypassed == 1) {
                            // 只在首条打 warn：真在刷循环时这里每轮命中，全打会把日志刷没。
                            // 累计次数进 trace 属性，事后仍能看出"到底跳过了多少次"。
                            log.session(sessionId).warn("空转拦停已被配置放开（doom_loop=allow），"
                                            + "重复调用不再拦截：tool={} 已连续同参同输出 {} 次；"
                                            + "要恢复拦截请删掉 grant/规则里的 doom_loop",
                                    c.name, stalled);
                        }
                        if (sp != null) sp.attribute("doom_bypassed", bypassed);
                    } else if (cfg == Rule.Action.ASK) {                    Rule.Decision dd = approvals.request(ctx, c.callId + "-doom", sessionId, "doom_loop",
                            c.name, String.format(EnginePrompts.DOOM_LOOP_STALLED, c.name, stalled),
                            config.approvalTimeoutMs());
                    if (!dd.allowed()) {
                        rs.blocked = !config.continueLoopOnDeny();
                        log.session(sessionId).warn("doom_loop 人工拒绝 tool={} 重复 {} 次 blocked={}",
                                c.name, stalled, rs.blocked);
                        return engineAuthored(ToolOutput.error(String.format(EnginePrompts.DOOM_LOOP_STALLED, c.name, stalled)), "doom_stall");
                    }
                    log.session(sessionId).warn("doom_loop 人工放行 tool={} 重复 {} 次", c.name, stalled);
                    rs.doom.forget(c.name, c.args);   // 放行即重置，避免下一轮又立刻触线
                } else {
                    rs.doomDenials++;
                    log.session(sessionId).warn("doom_loop 空转拦停 tool={} 同参同输出已 {} 次 拦停序号={} args={}",
                            c.name, stalled, rs.doomDenials,
                            dev.harnessj.log.Redaction.truncate(c.args, 120));
                    if (rs.doomDenials >= ContextDefaults.DEF_DOOM_DENY_BUDGET) {
                        // 模型无视硬证据原样重试到第三回：不是没看懂，是这条路真的走不通。
                        // 继续跑只会重复烧 turn 预算，不如显式终止并说明原因。
                        rs.blocked = true;
                        log.session(sessionId).warn("doom_loop 拦停超预算，终止本轮 tool={}", c.name);
                        return engineAuthored(ToolOutput.error(String.format(EnginePrompts.DOOM_LOOP_ABORTED, rs.doomDenials)), "doom_aborted");
                    }
                    // 不置 rs.blocked：continueOnDeny 语义下本轮继续，让模型看到证据后自己换路。
                    return engineAuthored(ToolOutput.error(String.format(EnginePrompts.DOOM_LOOP_STALLED, c.name, stalled)), "doom_stall");
                }
            }
            // ② 权限决策：bash 走拆链 + arity；其余按工具键。工具内部可再细粒度 ask。
            BaseTool.AskGateway ask = (tool, resource) -> gateFor(ctx, sessionId, c.callId, tool, resource, rs);
            if ("bash".equals(c.name)) {
                String cmd = EngineSupport.extractCommand(c.args);
                Rule.Decision d = permission.decideCommand(cmd);
                if (d.action() == Rule.Action.DENY) {
                    rs.blocked = !config.continueLoopOnDeny();
                    log.session(sessionId).warn("权限拒绝 tool=bash reason={} blocked={} cmd={}", d.reason(),
                            rs.blocked, dev.harnessj.log.Redaction.truncate(cmd, 120));
                    return engineAuthored(ToolOutput.error(EnginePrompts.PERM_DENIED_PREFIX + d.reason()), "perm_denied");
                }
                if (d.action() == Rule.Action.ASK) {
                    Rule.Decision r = approvals.request(ctx, c.callId, sessionId, "bash", cmd, d.reason(),
                            config.approvalTimeoutMs());
                    if (!r.allowed()) {
                        rs.blocked = !config.continueLoopOnDeny();
                        log.session(sessionId).warn("人工拒绝 tool=bash reason={} blocked={}", r.reason(), rs.blocked);
                        return engineAuthored(ToolOutput.error(EnginePrompts.HUMAN_REJECTED_PREFIX + r.reason()), "human_rejected");
                    }
                }
            }
            ToolOutput out = registry.execute(toolCtx, sessionId, c.callId, workDir, c.name, c.args, history, ask);
            // 执行后才记账：拿真实输出去和历史比。同输出→空转计数累加，不同→重置（在推进）。
            // 旧实现在执行前无条件 +1、成功即 remove(fp)，既误伤迭代式验证，
            // 又造成「成功一次清零 → 再攒 3 次 → 又等 15min」的锯齿式周期惩罚。
            rs.doom.record(c.name, c.args, out.output());
            if (out.isError()) {
                // Recovery 注入：错误码 → 排障提示。[JC F-14]
                // 刻意<b>不再</b>把提示拼进 out.output()：工具原文必须字节级原样，
                // 引擎文案经 metadata 带出，落库时另起一个 origin=ENGINE 的 part。
                Recovery.Enhanced en = Recovery.split(c.name, out.output());
                if (en.injected()) {
                    // 不再 ToolOutput.error(...) 重建：那是个把 title/attachments/metadata 抹掉的空操作
                    out = out.withMeta(HINT_KEY, en.hint());
                }
            }
            if (sp != null) sp.attribute("is_error", out.isError());
            if (out.isError()) {
                log.session(sessionId).with("tool", c.name).warn("工具执行失败 args={} output={}",
                        dev.harnessj.log.Redaction.truncate(c.args, 120),
                        dev.harnessj.log.Redaction.truncate(out.output(), 240));
            }
            return out;
        } finally {
            if (sp != null) sp.end();
        }
    }

    // publishBudget / logOverflowCheck / ratioOf / sampleRatio 已搬至 WindowGauge（拆分第四步）：
    // 两个 per-session 缓存（动态密度 + 窗口回落）随实现一起走，见 WindowGauge 类注释的不对称清理说明。

    private BaseTool.AskGateway.Verdict gateFor(Ctx ctx, String sessionId, String callId, String tool, String resource,
                                                RunState rs) {
        Rule.Decision d = permission.decide(tool, resource);
        if (d.allowed()) return BaseTool.AskGateway.Verdict.ALLOW;
        if (d.action() == Rule.Action.DENY) return BaseTool.AskGateway.Verdict.DENY;
        Rule.Decision r = approvals.request(ctx, callId + ":" + tool, sessionId, tool, resource, d.reason(),
                config.approvalTimeoutMs());
        if (!r.allowed()) rs.blocked = !config.continueLoopOnDeny();
        return r.allowed() ? BaseTool.AskGateway.Verdict.ALLOW : BaseTool.AskGateway.Verdict.DENY;
    }

    private List<Message> buildHistory(String sessionId) {
        return buildHistoryView(sessionId, true);
    }

    /**
     * 投影视图（整形后的列表）。{@code announce=false} 时纯读：不发 {@code Events.ViewShaped}、
     * 不打 shaped 日志 —— 供 {@link CompactionCoordinator} 执行前复测用。
     * 复测每次都<b>重算</b>而不复用本轮快照：同一次 drain 里前一条压缩真跑过后历史已被 prune，
     * 拿旧快照必然仍判触线 → 复测形同不存在，连挤照旧。
     */
    private List<Message> buildHistoryView(String sessionId, boolean announce) {
        List<Message> msgs = new ArrayList<>();
        // system 按静态段分多条：Provider 据此在段尾打 cache_control（拼接结果与单条一致）。
        for (String seg : composer.segments(workDirOf(sessionId), config.planMode())) {
            msgs.add(Message.system(Ids.next(), seg));
        }
        msgs.addAll(store.workingMemory(sessionId));
        // 视图整形：token 比例水位（usable×view_watermark_ratio，含下限）+ 按轮保护区。[JC F-12]
        // "先 normalize 再 shape"的口径契约随实现搬至 HistoryView（与计量/发送同源那条硬约束在类注释里）。
        // 这里只负责取数：workingMemory / ratio / watermark / viewProtectTurns —— §D3 收口规矩。
        double ratio = gauge.ratio(sessionId).ratio();
        int wm = config.compaction().viewWatermark(gauge.limit(sessionId));
        HistoryView.View v = HistoryView.shape(msgs, compactor, ratio, wm,
                config.compaction().viewProtectTurns());
        if (v.changed() && announce) {
            clog.session(sessionId).info("view shaped watermark={} maskedMessages={} history={} ratio={}",
                    wm, v.masked(), v.normalized().size(), ratio);
            try {
                bus.publish(new Events.ViewShaped(sessionId, wm, v.masked(), v.rawCount()));
            } catch (Exception ignore) {
            }
        }
        return v.shaped();
    }

    private List<ToolDefinition> visibleTools() {
        return permission.filterVisible(registry.getAvailableTools());
    }

    private ToolRegistry subRegistry() {
        // 子智能体只读沙箱：read + glob/grep + bash（task/todowrite 由权限继承默认 deny 挡在可见集外）。
        // glob/grep 必须在场：探路者的主业就是检索，缺了它只能退回 bash find，正好撞满 shell 超时。
        // [JC F-09][详细设计 §5.5 explore = read/glob/grep/bash 只读子集]
        ToolRegistry r = new ToolRegistry(new dev.harnessj.tool.Truncate(config.workDir().resolve(EngineDefaults.DEF_DATA_DIR)));
        r.register(new dev.harnessj.tool.builtin.ReadTool());
        r.register(new dev.harnessj.tool.builtin.GlobTool());
        r.register(new dev.harnessj.tool.builtin.GrepTool());
        r.register(new dev.harnessj.tool.builtin.BashTool());
        r.register(new dev.harnessj.tool.builtin.WebFetchTool());   // 探路者最常需要抓文档
        // 横切链必须接过来，否则子智能体里的 bash 完全不被计时/审计 —— 而"子智能体卡在一条
        // find 上跑了 40 秒"恰是最难排查、也最该被看见的场景。采集器自己会把子会话归并到父会话。
        r.inheritMiddlewares(registry);
        return r;
    }

    /**
     * 权限继承：父 deny 集 + 防递归默认 deny(task/todowrite)。[OC subagent-permissions.ts:14-27]
     */
    private PermissionEngine derivePermission() {
        PermissionEngine parent = permission;
        RuleSet deny = new RuleSet();
        for (String t : PermissionDefaults.DEF_SUBAGENT_DENY_TOOLS) {
            deny.add(new Rule(t, PermissionDefaults.DEF_WILDCARD, Rule.Action.DENY));
        }
        DefaultPermissionEngine derived = new DefaultPermissionEngine(RuleSet.yolo(), null, null);
        return new PermissionEngine() {
            @Override
            public Rule.Decision decide(String tool, String resource) {
                Rule.Decision p = parent.decide(tool, resource);
                if (p.action() != Rule.Action.ALLOW) return p;
                return derived.decide(tool, resource);
            }

            @Override
            public void grant(String tool, String pattern, boolean persist) {
                parent.grant(tool, pattern, persist);
            }
        };
    }

    private Message withToolState(String sessionId, Call c, ToolOutput out) {
        List<Message> all = store.messages(sessionId);
        for (Message m : all) {
            if (m.toolCalls().stream().anyMatch(t -> t.callId().equals(c.callId))) {
                List<Part> ps = new ArrayList<>();
                for (Part p : m.parts()) {
                    if (p instanceof Part.ToolCallPart tc && tc.callId().equals(c.callId)) {
                        Part.ToolState st = out.isError()
                                ? new Part.ToolState.Failed(System.currentTimeMillis(), out.output(), false)
                                : new Part.ToolState.Completed(System.currentTimeMillis(), null, out.output());
                        ps.add(tc.withState(st));
                    } else {
                        ps.add(p);
                    }
                }
                return m.withParts(List.copyOf(ps));
            }
        }
        return null;
    }

    /**
     * 会话被删除时的缓存收尾（拆分评估 §D1③）。<b>仅供删除会话的路径调用</b>
     * （CLI {@code harness delete} / Web {@code /api/delete}），不要在 run 边界调用。
     *
     * <p>为什么挂在删除而不是 run 结束：{@code tokenRatios} 的真源在 store、跨 run 复用，
     * run 结束即清等于废掉"重启不回落冷启动"（拍板②）；而 {@code limitOverrides} 无真源，
     * 会话删除是它唯一的清理点——不清就是纯泄漏。两者都在本方法里 evict，语义一致、理由相反。
     *
     * <p>刻意不提供通用的 {@code evictSession} public API：清理时机是引擎内部不变式
     * （"evict 时机 == 会话生命周期"），开成通用入口就会有人往 run 边界上挂。
     */
    public void onSessionDeleted(String sessionId) {
        gauge.evict(sessionId);
    }

    /**
     * 手动压缩（CLI {@code /compact} / {@code harness compact}）：插入一条非 auto 的压缩任务并就地执行摘要轨。
     * 与 auto=false 解耦——配置关掉自动压缩时，手动入口仍可用。
     */
    public void compactNow(Ctx ctx, String sessionId) throws Exception {
        clog.session(sessionId).info("手动压缩请求 /compact");
        triggerCompaction(ctx, sessionId, "manual", false, false, gauge.lastMeasuredUsage(sessionId), 0L, new RunState());
        List<Task> tasks = store.peekTasks(sessionId);
        if (!tasks.isEmpty()) handleTasks(ctx, sessionId, tasks);
        // 压完就地补一帧：/compact 是唯一"没有 LLM step 却把窗口大幅降下来"的状态变更，
        // 不补的话页面要等下次运行才回落（用户会以为没压）。
        emitWindowNow(ctx, sessionId, "after_compact");
    }

    /**
     * 以当前投影视图即时算一帧快照（没有正在组装的 body 时用：手动压缩后、事后观测）。
     * 与 {@code streamOnce} 两处同口径：先 normalize 再计量，锚点取投影内最后一条带实测 usage 的 assistant。
     */
    private void emitWindowNow(Ctx ctx, String sessionId, String phase) {
        List<Message> body = HistoryView.normalize(buildHistory(sessionId));
        Message anchor = HistoryView.anchorOf(body);
        PromptSizer.Budget b = PromptSizer.measure(body, visibleTools());
        gauge.emit(ctx, sessionId, phase, 0, anchor == null ? null : anchor.usage(),
                anchor == null ? b.total() : PromptSizer.deltaSince(body, anchor), body.size());
    }

    // limitFor / watermark / onProviderOverflow / emitContextWindow / lastUsage 已搬至 WindowGauge
    // （拆分第四步）。对外只经 gauge.* 访问，判定/观测/预算三处共用同一份生效窗口，不在别处复算。
    // enqueueCompaction 随拆分第六步删除：全工程零调用点（重启遗留任务由 store 的持久化队列自己重放）。

    /**
     * 压缩触发点归一 → {@link CompactionCoordinator#request}（拆分第六步）。
     * 薄壳保留只为不动 5 处调用点（pre_check / stream_finish ×2 / provider_413 / manual）；
     * 去重与入队留痕的实现都在 Coordinator 里。
     */
    private void triggerCompaction(Ctx ctx, String sessionId, String reason, boolean auto, boolean overflow,
                                   Message.Usage usage, long deltaChars, RunState rs) {
        compactions.request(ctx, sessionId, reason, auto, overflow, usage, deltaChars, rs.turn);
    }

    /** 任务队列处理 → {@link CompactionCoordinator#drain}（拆分第六步）：含执行前复测与取消检查。 */
    private void handleTasks(Ctx ctx, String sessionId, List<Task> tasks) throws Exception {
        compactions.drain(ctx, sessionId, tasks);
    }

    // runCompaction / runCompactionMarker 已搬至 CompactionCoordinator（拆分第六步）：
    // 摘要轨执行、span 挂接、前后消息量对账，以及降级 marker。

    /**
     * 引擎注入记账：每条注入文案落一条 {@code injection} 事件，使"引擎在本会话写过什么"成为
     * <b>可查询的事实源</b>，而不是只活在会被压缩/复述的会话正文里。
     *
     * <p>读侧直接复用已有 {@code SessionStore.recentEventPayloads(sid,"injection",N)}，
     * 不需要为它新增存储层专用 API。用途：事后审计"为什么停/谁说了这句话"，
     * 以及将来把模型复述的"我看到注入"对照事实源证伪。
     *
     * <p>与 {@code publishBudget} 同原则：记账失败绝不阻断主循环。
     */
    /** 标记「正文整段由引擎书写」，交回回填处改走 {@link Message#engineObservation}。 */
    private static ToolOutput engineAuthored(ToolOutput out, String kind) {
        return out.withMeta(ENGINE_AUTHORED_KEY, Boolean.TRUE).withMeta(INJECTION_KIND_KEY, kind);
    }

    private void recordInjection(String sessionId, int turn, String kind, String tool, String targetMessageId, String text) {
        try {
            store.appendEvent(sessionId, InjectionEvent.TYPE,
                    InjectionEvent.payload(kind, turn, tool, targetMessageId, text));
        } catch (Exception ignore) {
            // 观测写失败不影响推理链路
        }
    }


    /**
     * 收口留痕（P0 可观测性）。两轨：
     * <ul>
     *   <li><b>事件轨</b>：每步一条 {@code finish} 事件落库（几十字节，成本可忽略），
     *       是"截断/掐流/半句收口"事后唯一可回溯的凭据 —— 此前这些情况一律记 natural，
     *       排查只能靠人肉比对"文本是不是以冒号结尾"。</li>
     *   <li><b>日志轨</b>：只在<b>非 stop/tool-calls</b> 的异常收口打 WARN。正常一步一条
     *       会把日志刷没（本会话单 run 就有 67 步），而异常收口才是要被人看见的那一条。</li>
     * </ul>
     * 观测写失败绝不影响推理链路，故整体吞异常。
     */
    private void recordFinish(String sessionId, int turn, String finish, String providerFinish,
                              int toolCalls, int outputTokens, int textChars) {
        boolean abnormal = !Message.FINISH_STOP.equals(finish) && !Message.FINISH_TOOL_CALLS.equals(finish);
        try {
            store.appendEvent(sessionId, "finish",
                    EngineSupport.obj("turn", turn, "finish", finish, "providerFinish", providerFinish,
                            "toolCalls", toolCalls, "outputTokens", outputTokens, "textChars", textChars));
        } catch (Exception ignore) {
            // 观测写失败不影响推理链路
        }
        if (abnormal) {
            log.session(sessionId).with("turn", turn)
                    .warn("异常收口 finish={} provider原值={} 本步工具数={} 输出tok={} 正文字符={}"
                                    + "（非自然结束：内容可能不完整，勿当答完）",
                            finish, providerFinish == null ? "无(该provider未发Finish)" : providerFinish,
                            toolCalls, outputTokens, textChars);
        }
    }

    /**
     * 「提前交卷」形状检测 —— <b>纯观测，不改控制流、不注入、不补发</b>。
     *
     * <p>形状：模型自己回 end_turn 收工、一个工具都没发，正文只有一句计划
     * （实测样本「让我看一下预检/视图这一块的日志和实际会话库里的痕迹。」27 字符），
     * 会话就此停在半路，用户不得不手动发「继续」。
     *
     * <h3>为什么判点在这里，不在 {@code recordFinish}</h3>
     * 慢思考开着时 Phase1 规划轮<b>也是</b> stop + 零工具：全库 26 条 {@code stop+toolCalls=0}
     * 事件里 <b>11 条（42%）在同一 turn 之后又出现 tool-calls</b>。判据若挂在事件层，
     * 会把这 42% 的正常规划轮误判成交卷。而走到本方法 ⇔ {@code !hadCalls} ⇔
     * Phase2 亲自确认没吐工具（{@code :696} 的收口分层保证「出了工具」优先盖 tool-calls，
     * Phase1 永远漏不进来）。这条不是风格偏好，是数据决定的。
     *
     * <h3>为什么用长度而不用文本启发式</h3>
     * 6 条催更样本<b>全部以「。」结尾</b>，语法上是完整句子，「以冒号/无主语收尾」这类
     * 启发式一条都抓不住；而长度上有实测断层（催更 27/41/54/94/130/174 vs 正常收尾最小 1430）。
     *
     * <h3>{@code output==0} 这一跳是为了不自测</h3>
     * {@code MockLlmClient} 脚本耗尽时显式发 {@code Finish(FINISH_STOP, Usage.ZERO)}，
     * 14 字符兜底文案 —— 与真实交卷同值同长度。若不排除，9 个 mock 测试文件的
     * 观测轨迹会被这条新事件污染（真启用补发时更会直接打穿
     * {@code FinishReasonPassthroughTest} 的封顶断言）。真实请求必然 output>0。
     *
     * <p>异常一律吞：观测绝不能影响推理链路（同 {@link #recordFinish}）。
     */
    private void detectPrematureStop(String sessionId, int turn, boolean lastStep, RunState rs) {
        if (lastStep || rs.lastStepTextChars < 0 || rs.toolSteps == 0
                || rs.lastStepOutput == 0
                || !Message.FINISH_STOP.equals(rs.lastFinish)
                || rs.lastStepTextChars > EngineDefaults.DEF_PREMATURE_STOP_MAX_CHARS) {
            return;
        }
        rs.prematureDetections++;
        String tail = rs.lastStepTail == null ? "" : rs.lastStepTail;
        // 三个标注维度都不参与判定，只为第 2 步提供裁决数据。理由：本判据把「短」等同于
        // 「没说完」，而 mock 全绿跑就给出了反例 —— 命中的 4 条里「好」「全部完成」
        // 「两个大参数调用都跑完了」都是<b>合法的短收尾</b>（结论本就该短）。
        // 所以真实命中率必须按这三档拆开统计，否则阈值 200 的精确率无从判断：
        //   asking —— 征求授权（「要我提交吗？」）：必须豁免，否则 nudge 等于授权越权写操作；
        //   plan   —— 声明还有动作（「让我看一下 X」）：这才是真正要救的那一档；
        //   concl  —— 宣布这步做完（「已确认」「完成」）：合法收工，跟着 asking 一起豁免。
        boolean asking = EngineSupport.isAsking(tail);
        boolean plan = EngineSupport.isPlanTail(tail);
        boolean concl = EngineSupport.isConclusionTail(tail);
        try {
            store.appendEvent(sessionId, "premature_stop_detected",
                    EngineSupport.obj("turn", turn, "chars", rs.lastStepTextChars,
                            "output", rs.lastStepOutput, "toolSteps", rs.toolSteps,
                            "providerFinish", rs.lastProviderFinish,
                            "asking", asking, "plan", plan, "concl", concl, "tail", tail));
        } catch (Exception ignore) {
            // 观测写失败不影响推理链路
        }
        // 首条打 WARN，之后只累加计数与写事件：steering（运行中转向）会让同一 run 多次命中，
        // 全打就把日志刷没了；一条不发又回到"防护静默空转没人知道"。同 doomBypassed 的取舍。
        if (rs.prematureDetections == 1) {
            log.session(sessionId).with("turn", turn)
                    .warn("疑似提前交卷：end_turn 且零工具，正文仅 {} 字符（本 run 已出工具 {} 步，"
                                    + "turn={}）尾句={} 征询={} 计划={} 结论={} —— 当前仅观测，未补发",
                            rs.lastStepTextChars, rs.toolSteps, turn, tail, asking, plan, concl);
        }
    }

    private RunResult summarize(Session s, int turns, String stopReason) {
        return new RunResult(turns, stopReason,
                s == null ? 0 : s.totalCost(), s == null ? 0 : s.inputTokens(), s == null ? 0 : s.outputTokens());
    }

    // RunState 已搬至同包独立文件（拆分第一步，内容逐字节未改，仅可见性放宽为 package-private）。

    private record Call(String callId, String name, String args) {
    }

    public record RunResult(int turns, String stopReason, double totalCost, long inputTokens, long outputTokens) {
    }
}
