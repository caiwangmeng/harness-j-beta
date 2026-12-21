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
import dev.harnessj.llm.HistoryFlattener;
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
import java.util.concurrent.ConcurrentHashMap;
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
    /** 动态 Tokenizer 累计态：per-session 两个 double，真源在 store，此处只是缓存视图。 */
    private final Map<String, TokenRatioEstimator> tokenRatios = new ConcurrentHashMap<>();
    /** per-session 窗口实测回落（CTX-04）：provider 报溢出后下调声明 context， serve 多会话共用引擎须按会话隔离。 */
    private final Map<String, ModelLimit> limitOverrides = new ConcurrentHashMap<>();

    public AgentEngine(LlmClient llm, ToolRegistry registry, SessionStore store,
                       PermissionEngine permission, ApprovalManager approvals, EventBus bus,
                       EngineConfig config) {
        this(llm, registry, store, permission, approvals, bus, config, SnapshotHook.noop(), null);
    }

    public AgentEngine(LlmClient llm, ToolRegistry registry, SessionStore store,
                       PermissionEngine permission, ApprovalManager approvals, EventBus bus,
                       EngineConfig config, SnapshotHook snapshots,
                       SummaryCompactor.CompactionService compactionService) {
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
    }

    private static String extractCommand(String argsJson) {
        try {
            var node = dev.harnessj.tool.ToolRegistry.mapper()
                    .readTree(argsJson == null || argsJson.isBlank() ? "{}" : argsJson);
            return node.path("command").asText(argsJson == null ? "" : argsJson);
        } catch (Exception e) {
            return argsJson == null ? "" : argsJson;
        }
    }

    // ------------------------------------------------------------------
    //  public entry
    // ------------------------------------------------------------------

    private static String taskIdOf(Task t) {
        return t instanceof Task.Compaction c ? c.taskId() : ((Task.Subtask) t).taskId();
    }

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
    private static boolean isFinishedText(Message m) {
        String f = m.finishReason();
        return Message.FINISH_STOP.equals(f) || Message.FINISH_REFUSAL.equals(f);
    }

    /** 该收口是否「外力截断」——需要补发而非收工的那一类。 */
    private static boolean isTruncatedFinish(String f) {
        return Message.FINISH_LENGTH.equals(f) || Message.FINISH_STREAM_TRUNCATED.equals(f);
    }

    private static int countToolPrefix(List<Part> ps) {
        int i = 0;
        for (Part p : ps) {
            if (p instanceof Part.Reasoning) i++;
            else break;
        }
        return i;
    }

    // ------------------------------------------------------------------
    //  main loop
    // ------------------------------------------------------------------

    private static String preview(String s) {
        if (s == null) return "";
        int max = EngineDefaults.DEF_PREVIEW_CHARS;
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    // ------------------------------------------------------------------
    //  one LLM round: stream → parts → tools
    // ------------------------------------------------------------------

    private static Message last(List<Message> msgs, Message.Role role) {
        Message found = null;
        for (Message m : msgs) {
            if (m.role() == role && (found == null || m.id().compareTo(found.id()) > 0)) found = m;
        }
        return found;
    }

    // ------------------------------------------------------------------
    //  tool execution (Fork-Join)
    // ------------------------------------------------------------------

    private static Message lastNonObservation(List<Message> msgs, Message.Role role) {
        Message found = null;
        for (Message m : msgs) {
            if (m.role() == role && !m.isObservation() && (found == null || m.id().compareTo(found.id()) > 0))
                found = m;
        }
        return found;
    }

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
            String derived = derivedTitle(userText);
            if (!derived.isEmpty()) store.setTitle(sessionId, derived);
        });
    }

    static String derivedTitle(String text) {
        if (text == null) return "";
        String oneLine = text.strip().replaceAll("\\s+", " ");
        if (oneLine.length() > 40) oneLine = oneLine.substring(0, 40).stripTrailing() + "…";
        return oneLine;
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
                approvals, bus, subCfg);
        subEngine.run(ctx, sid, taskPrompt);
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
                Message lastAssistant = last(history, Message.Role.ASSISTANT);
                Message lastUser = lastNonObservation(history, Message.Role.USER);

                // 任务队列优先（compaction/subtask 是持久化任务消息）。[OC prompt.ts:1144]
                List<Task> tasks = store.peekTasks(sessionId);
                if (!tasks.isEmpty()) {
                    handleTasks(ctx, sessionId, tasks);
                    continue;
                }

                // 三重退出条件。[OC prompt.ts:1111-1130]
                if (lastAssistant != null && !lastAssistant.hasUnresolvedTools()
                        && (lastUser == null || lastAssistant.id().compareTo(lastUser.id()) > 0)
                        && isFinishedText(lastAssistant)) {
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
                                obj("turn", turn, "finish", effFinish,
                                        "resumes", rs.truncationResumes));
                        break;
                    }
                    rs.truncationResumes++;
                    clog.session(sessionId).with("turn", turn)
                            .warn("检测到截断收口，自动补发续写（第 {}/{} 次）finish={}",
                                    rs.truncationResumes, EngineDefaults.DEF_TRUNCATION_RESUME_LIMIT,
                                    effFinish);
                    store.appendEvent(sessionId, "truncation_resume",
                            obj("turn", turn, "finish", effFinish,
                                    "attempt", rs.truncationResumes));
                    // 不 break：落到下面的真实轮次，重发请求让模型接着把没写完的写完。
                }

                // 溢出预检（发送前）：判定与观测同源（CTX-01/18）——锚点走 usageAnchor（与观测侧同规则），
                // 无实测锚点时整段（含 tools）按密度估并收紧余量，不再"usage 缺失即哑火"。
                // 增量与真实 body 同源：在规范化视图上计量（已 prune 的旧 observation 按占位符计）。
                List<Message> preBody = HistoryFlattener.normalize(history);
                Message anchor = usageAnchor(preBody);
                long deltaChars = anchor == null
                        ? PromptSizer.measure(preBody, visibleTools()).total()
                        : PromptSizer.deltaSince(preBody, anchor);
                ContextMeter.Snapshot snap = ContextMeter.measure(anchor == null ? null : anchor.usage(),
                        deltaChars, ratioOf(sessionId), limitFor(sessionId), config.compaction().reservedTokens(),
                        config.compaction().threshold(), preBody.size());
                if (snap.overWatermark()) {
                    logOverflowCheck(sessionId, snap, turn);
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
                                    obj("reason", "auto_off", "turn", turn, "watermark", snap.watermark()));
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
                        onProviderOverflow(sessionId);
                        clog.session(sessionId).with("turn", turn)
                                .warn("provider 报上下文溢出，转压缩路径 recovery={}", rs.overflowRecoveries);
                        triggerCompaction(ctx, sessionId, "provider_413", true, true, lastUsage(sessionId), 0L, rs);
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
                SummaryCompactor.prune(store, sessionId, config.compaction().pruneProtect(limitFor(sessionId)),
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
        List<Message> body = HistoryFlattener.normalize(history);
        PromptSizer.Budget budget = PromptSizer.measure(body, tools);
        publishBudget(sessionId, budget, body.size(), ratioOf(sessionId));
        // 上下文快照（发请求前）：锚点=最后一条带实测 usage 的 assistant，其后新增按动态密度补齐；
        // 没有任何实测基线（首轮/恢复未跑过）则整段 body 按密度估，快照标 estimated 供页面打「~」。
        Message anchor = usageAnchor(body);
        emitContextWindow(ctx, sessionId, "pre_request", rs.turn, anchor == null ? null : anchor.usage(),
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
                    bus.publish(new Events.ToolCallStarted(sessionId, tcr.callId(), tcr.name(), preview(args)));
                }
                case LlmEvent.StepFinish sf -> usageRef.set(sf.usage());
                case LlmEvent.Finish f -> {
                    // 收口原值必须留痕：此前这里只读 f.usage()，reason 被整个丢弃，
                    // 于是 length/掐流/半句收口在日志与库里全都长成 natural，无法归因。
                    providerFinish[0] = f.finishReason();
                    if (f.usage() != null) usageRef.set(f.usage());
                    // 流内触发点语义：本轮请求的 prompt 实测值自己贴线 → "已溢出"（overflow=true）。
                    // "P 未过线但下一轮会过"的投影归发送前预检负责（下一轮循环顶必在再发请求前执行，无漏判窗口）。
                    ModelLimit fl = limitFor(sessionId);
                    needsCompaction.set(config.compaction().auto() && Overflow.isOverflow(f.usage(),
                            fl, fl.maxOutputTokens(), config.compaction().reservedTokens(),
                            0L, config.compaction().threshold()));
                }
                default -> { /* TextStart/End 等：缓冲即可 */ }
            }
        });

        // 采样（每个 LLM step 一次，粒度=本次请求）：分子=真实 prompt tokens，分母=写进 body 的文本量。
        // 无效样本由估算器内部跳过；有效则落 session meta，重启不回落冷启动。
        sampleRatio(sessionId, budget.total(), usageRef.get());

        // 组装本 assistant 消息 parts（顺序：推理 → 文本 → 工具 → StepFinish 结算）。
        if (!reasonBuf.isEmpty()) newParts.add(0, new Part.Reasoning(reasonBuf.toString(), 0, 0));
        if (!textBuf.isEmpty())
            newParts.add(thinking ? 0 : countToolPrefix(newParts), new Part.Text(textBuf.toString(), false));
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
            emitContextWindow(ctx, sessionId, "measured", rs.turn, measured,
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
            bus.publish(new Events.ToolCallDone(sessionId, c.callId(), c.name, out.isError(), preview(out.output()), false));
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
            sp.attribute("args", preview(c.args));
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
                String cmd = extractCommand(c.args);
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

    /**
     * prompt 三段体积（字符）+ 当前动态密度（无余量原值）→ 事件 + event 表，供"该砍哪块"排障。
     */
    private void publishBudget(String sessionId, PromptSizer.Budget b, int messages, TokenRatioEstimator est) {
        try {
            double ratio = est.ratio();
            Events.PromptBudget e = new Events.PromptBudget(sessionId, b.system(), b.tools(), b.history(),
                    messages, ratio);
            bus.publish(e);
            store.appendEvent(sessionId, "prompt_budget", "{\"system\":" + b.system() + ",\"tools\":" + b.tools()
                    + ",\"history\":" + b.history() + ",\"messages\":" + messages + ",\"ratio\":" + ratio + "}");
        } catch (Exception ignore) {
            // 观测失败绝不阻断主循环
        }
    }

    /**
     * 溢出预检留痕（CTX-01/14）：判定与观测同源的快照落 {@code overflow_check} 事件 + 专线日志，
     * 含基线/增量/余量/水位与是否触线，便于复盘"为什么判成"。观测写失败绝不阻断主循环。
     */
    private void logOverflowCheck(String sessionId, ContextMeter.Snapshot snap, int turn) {
        try {
            store.appendEvent(sessionId, "overflow_check",
                    obj("anchorTokens", snap.anchorTokens(), "deltaChars", snap.deltaChars(),
                            "ratio", snap.ratio(), "estimated", snap.estimated(),
                            "used", snap.used(), "guarded", snap.guarded(),
                            "watermark", snap.watermark(), "over", snap.overWatermark(),
                            "threshold", config.compaction().threshold(), "turn", turn));
            clog.session(sessionId).with("turn", turn)
                    .info("overflow 预检触线 used={} guarded={} watermark={} estimated={} ratio={}",
                            snap.used(), snap.guarded(), snap.watermark(), snap.estimated(), snap.ratio());
        } catch (Exception ignore) {
            // 观测失败绝不阻断主循环
        }
    }

    /**
     * 取本会话的动态密度估算器：内存缓存，缺省从 store 的 session meta 水合，冷启动兜底。
     */
    private TokenRatioEstimator ratioOf(String sessionId) {
        return tokenRatios.computeIfAbsent(sessionId, id -> {
            double[] st = store.loadRatioState(id);
            return st == null ? TokenRatioEstimator.coldStart() : new TokenRatioEstimator(st[0], st[1]);
        });
    }

    /**
     * 用本次请求的真实 prompt tokens / body 文本量喂一个样本；有效即落盘。
     */
    private void sampleRatio(String sessionId, long promptChars, Message.Usage usage) {
        if (usage == null) return;
        TokenRatioEstimator est = ratioOf(sessionId);
        if (est.sample(promptChars, usage.promptTokens())) {
            store.saveRatioState(sessionId, est.sTokens(), est.sChars());
        }
    }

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
        List<Message> msgs = new ArrayList<>();
        // system 按静态段分多条：Provider 据此在段尾打 cache_control（拼接结果与单条一致）。
        for (String seg : composer.segments(workDirOf(sessionId), config.planMode())) {
            msgs.add(Message.system(Ids.next(), seg));
        }
        msgs.addAll(store.workingMemory(sessionId));
        // 视图整形：token 比例水位（usable×view_watermark_ratio，含下限）+ 按轮保护区。[JC F-12]
        // 先规范化再整形（与计量/发送同契约）：已 prune 的 observation 按占位符计水位，
        // 掩码作用于真正进 body 的 observation 文本；streamOnce 内的 normalize 幂等。
        List<Message> normalized = HistoryFlattener.normalize(msgs);
        double ratio = ratioOf(sessionId).ratio();
        int wm = config.compaction().viewWatermark(limitFor(sessionId));
        List<Message> shaped = compactor.compact(normalized, ratio, wm, config.compaction().viewProtectTurns());
        if (shaped != normalized) {
            int masked = 0;
            for (int i = 0; i < shaped.size() && i < normalized.size(); i++) {
                if (shaped.get(i) != normalized.get(i)) masked++;
            }
            clog.session(sessionId).info("view shaped watermark={} maskedMessages={} history={} ratio={}",
                    wm, masked, normalized.size(), ratio);
            try {
                bus.publish(new Events.ViewShaped(sessionId, wm, masked, msgs.size()));
            } catch (Exception ignore) {
            }
        }
        return shaped;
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
     * 手动压缩（CLI {@code /compact} / {@code harness compact}）：插入一条非 auto 的压缩任务并就地执行摘要轨。
     * 与 auto=false 解耦——配置关掉自动压缩时，手动入口仍可用。
     */
    public void compactNow(Ctx ctx, String sessionId) throws Exception {
        clog.session(sessionId).info("手动压缩请求 /compact");
        triggerCompaction(ctx, sessionId, "manual", false, false, lastUsage(sessionId), 0L, new RunState());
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
        List<Message> body = HistoryFlattener.normalize(buildHistory(sessionId));
        Message anchor = usageAnchor(body);
        PromptSizer.Budget b = PromptSizer.measure(body, visibleTools());
        emitContextWindow(ctx, sessionId, phase, 0, anchor == null ? null : anchor.usage(),
                anchor == null ? b.total() : PromptSizer.deltaSince(body, anchor), body.size());
    }

    private void enqueueCompaction(String sessionId, boolean auto, boolean overflow) {
        store.enqueueTask(sessionId, new Task.Compaction(Ids.next(), auto, overflow, "restart"));
    }

    /** 观测用极简 JSON 对象（字符串值自动加引号并转义，数字/布尔原样）。 */
    private static String obj(Object... kv) {
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i + 1 < kv.length; i += 2) {
            if (i > 0) sb.append(',');
            sb.append('"').append(kv[i]).append("\":");
            Object v = kv[i + 1];
            if (v instanceof String str) {
                sb.append('"').append(str.replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
            } else {
                sb.append(v);
            }
        }
        return sb.append('}').toString();
    }

    /** 生效窗口（CTX-04）：优先取本会话实测回落值，缺省用装配声明值。判定/观测/三轨预算统一走它。 */
    private ModelLimit limitFor(String sessionId) {
        return limitOverrides.getOrDefault(sessionId, config.limit());
    }

    /** 生效水位线（观测统一口径：日志/事件与判定同源，不在别处再算一遍）。 */
    private long watermark(String sessionId) {
        ModelLimit l = limitFor(sessionId);
        return Overflow.usableTokens(l, l.maxOutputTokens(),
                config.compaction().reservedTokens(), config.compaction().threshold());
    }

    /**
     * provider 报溢出后的窗口实测回落（CTX-04）：把本会话 usable 基数下调到最近实测 prompt×1.1
     * （无实测则按当前 body 估算），让后续预检/流内判定提前触线，而非一错到底。WARN + 落事件，不静默。
     */
    private void onProviderOverflow(String sessionId) {
        // 回落需要一个可信实测锚点（最近一次成功请求的 prompt）；无实测则不臆测窗口，交由反应式压缩兜底。
        Message.Usage last = lastUsage(sessionId);
        if (last == null) return;
        ModelLimit cur = limitFor(sessionId);
        long adjusted = (long) (last.promptTokens() * 1.1);
        if (adjusted <= 0 || adjusted >= cur.context()) return;
        limitOverrides.put(sessionId, new ModelLimit((int) adjusted, cur.input(), cur.output()));
        clog.session(sessionId).warn("上下文窗口实测回落 context={}→{} measuredPrompt={}（provider 报溢出，CTX-04）",
                cur.context(), adjusted, last.promptTokens());
        try {
            store.appendEvent(sessionId, "context_limit_adjusted",
                    obj("from", cur.context(), "to", adjusted, "measuredPrompt", last.promptTokens()));
        } catch (Exception ignore) {
            // 观测失败绝不阻断主循环
        }
    }

    /**
     * 观测锚点：视图里最后一条<b>带实测 usage</b> 的 assistant。压缩摘要/中断占位等 usage=null 的消息
     * 不能当基线（否则把未度量过的旧值当真实占用）。[Codex history.rs:last_server_reported_usage_item_count]
     *
     * <p>另一条更隐蔽的规则：锚点必须<b>不早于视图里最近一次摘要</b>。压缩重写了历史，那次实测对应的
     * 是"被摘要掉的旧内容"，再拿它当基线会让页面压完仍显示高位（Crush 在 applyCheckpointCounters 里
     * 同样把计数换成压缩后的估算并标 estimated）。返回 null 即"当前视图没有可信实测基线"，整段按密度估。
     */
    private static Message usageAnchor(List<Message> msgs) {
        Message found = null;
        for (Message m : msgs) {
            if (m.role() != Message.Role.ASSISTANT || m.usage() == null) continue;
            if (found == null || m.id().compareTo(found.id()) > 0) found = m;
        }
        if (found == null) return null;
        for (Message m : msgs) {
            if (m.summary() && m.id().compareTo(found.id()) > 0) return null;
        }
        return found;
    }

    /**
     * 上下文窗口快照发射（每步两帧：pre_request 预测 / measured 实测）。三通道：
     * 事件流（SSE → 页面实时仪表）、{@code event} 表（刷新/回放经 {@code /api/stats} 读回）、
     * 当前 Span（单次 run 的耗时树上可见窗口）。数值口径全部出自 {@link ContextMeter}，
     * 页面只做除法与上色——不在前端复现判定逻辑。
     *
     * <p>与 {@code overflow_check}（判定过程留痕）分工不同：本节点是"当前状态"，那条是"为什么判成/没判成"。
     */
    private void emitContextWindow(Ctx ctx, String sessionId, String phase, int turn,
                                   Message.Usage anchor, long deltaChars, int messages) {
        try {
            ContextMeter.Snapshot s = ContextMeter.measure(anchor, deltaChars, ratioOf(sessionId),
                    limitFor(sessionId), config.compaction().reservedTokens(), config.compaction().threshold(),
                    messages);
            bus.publish(new Events.ContextWindow(sessionId, phase, turn, s.anchorTokens(), s.deltaChars(),
                    s.delta(), s.used(), s.guarded(), s.limit(), s.watermark(), s.known(), s.estimated(),
                    s.messages(), s.ratio()));
            // 键名与 SSE 事件字段严格一致：前端同一套渲染吃两条来源（实时事件 / /api/stats 读回）。
            store.appendEvent(sessionId, "context_window",
                    obj("phase", phase, "turn", turn, "anchorTokens", s.anchorTokens(),
                            "deltaChars", s.deltaChars(),
                            "delta", s.delta(), "used", s.used(), "guarded", s.guarded(), "limit", s.limit(),
                            "watermark", s.watermark(), "known", s.known(), "estimated", s.estimated(),
                            "messages", s.messages(), "ratio", Math.round(s.ratio() * 10000) / 10000d));
            Span sp = ctx.get(Ctx.SPAN_KEY, Span.class);
            if (sp != null) {
                sp.attribute("ctx_used", s.used());
                sp.attribute("ctx_limit", s.limit());
                sp.attribute("ctx_watermark", s.watermark());
                sp.attribute("ctx_estimated", s.estimated());
            }
        } catch (Exception ignore) {
            // 观测失败绝不阻断主循环
        }
    }

    /** 会话最后一次实测 usage（观测用）。 */
    private Message.Usage lastUsage(String sessionId) {
        List<Message> all = store.messages(sessionId);
        for (int i = all.size() - 1; i >= 0; i--) {
            if (all.get(i).usage() != null) return all.get(i).usage();
        }
        return null;
    }

    /**
     * 压缩触发点归一（轮前预检 / 流内触线 / 手动）：事件 + 日志 + 任务入队一处收口。
     * 观测写失败绝不阻断主循环。
     */
    private void triggerCompaction(Ctx ctx, String sessionId, String reason, boolean auto, boolean overflow,
                                   Message.Usage usage, long deltaChars, RunState rs) {
        TokenRatioEstimator est = ratioOf(sessionId);
        long prompt = usage == null ? 0L : usage.promptTokens();
        long rawExtra = est.estTokens(deltaChars);
        long extra = est.estDeltaWithMargin(deltaChars);
        long wm = watermark(sessionId);
        int messages = store.workingMemory(sessionId).size();
        Log l = clog.session(sessionId).with("turn", rs.turn).with("reason", reason);
        l.info("trigger prompt={} deltaChars={} extra={} estimated={} watermark={} ratio={} messages={} auto={} overflow={}",
                prompt, deltaChars, extra, prompt + rawExtra, wm, est.ratio(), messages, auto, overflow);
        try {
            bus.publish(new Events.CompactionStarted(sessionId, reason, auto, overflow, rs.turn, prompt, wm,
                    est.ratio(), messages));
            store.appendEvent(sessionId, "compaction_start",
                    obj("reason", reason, "auto", auto, "overflow", overflow, "turn", rs.turn,
                            "prompt", prompt, "deltaChars", deltaChars, "extra", extra,
                            "estimated", prompt + rawExtra, "watermark", wm, "ratio", est.ratio(),
                            "messages", messages));
        } catch (Exception ignore) {
        }
        store.enqueueTask(sessionId, new Task.Compaction(Ids.next(), auto, overflow, reason));
    }

    private void handleTasks(Ctx ctx, String sessionId, List<Task> tasks) throws Exception {
        for (Task t : tasks) {
            if (t instanceof Task.Compaction c) {
                runCompaction(ctx, sessionId, c);
            } else if (t instanceof Task.Subtask st) {
                Agent sub = Agent.subagent(config.model());
                String report = runSubagent(ctx, sub, st.prompt(), workDirOf(sessionId), sessionId);
                // 子智能体报告不是真人说的话，标 SUBAGENT（同样不该占"真人轮"名额）
                store.appendMessage(sessionId, Message.engineUser(Ids.next(),
                        String.format(EnginePrompts.TASK_REPORT_WRAP, st.taskId(), report), Part.Origin.SUBAGENT));
            }
            store.completeTask(sessionId, taskIdOf(t));
        }
    }

    /**
     * 摘要轨执行：挂 Compaction span（Tracer 零改动即进 trace JSON）+ 耗时 + 前后消息量事件。
     * 细节决策（tailBudget/tailStart/headChars）由 harness-context 的专线日志给出，这里不重复。
     */
    private void runCompaction(Ctx ctx, String sessionId, Task.Compaction c) throws Exception {
        String reason = c.reason() == null ? "restart" : c.reason();
        int before = store.messages(sessionId).size();
        long beforePrompt = c.taskId() != null && lastUsage(sessionId) != null ? lastUsage(sessionId).promptTokens() : 0L;
        Ctx cctx = Span.start(ctx, "Compaction");
        Span cs = cctx.get(Ctx.SPAN_KEY, Span.class);
        long t0 = System.nanoTime();
        boolean ok = false;
        String err = null;
        try {
            if (compactionService != null) {
                compactionService.compact(cctx, sessionId, c); // LLM 语义摘要轨。[F-24]
            } else {
                runCompactionMarker(sessionId, c);
            }
            ok = true;
        } catch (Exception e) {
            err = String.valueOf(e);
            throw e;
        } finally {
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            int after = store.messages(sessionId).size();
            int dropped = Math.max(0, before + 2 - after);   // 新增 marker/summary 两条
            if (cs != null) {
                cs.attribute("reason", reason);
                cs.attribute("auto", c.auto());
                cs.attribute("overflow", c.overflow());
                cs.attribute("messages_before", before);
                cs.attribute("messages_after", after);
                cs.attribute("ok", ok);
                cs.end();
            }
            Log l = clog.session(sessionId).with("reason", reason);
            if (ok) {
                l.info("done ms={} messages={}→{} promptBefore={} mode={}", ms, before, after, beforePrompt,
                        compactionService != null ? "llm-summary" : "marker-only");
            } else {
                l.error("failed ms={} mode={} error={}", ms, compactionService != null ? "llm-summary" : "marker-only",
                        dev.harnessj.log.Redaction.truncate(err, 200));
            }
            try {
                bus.publish(new Events.CompactionFinished(sessionId, reason, ok, ms, beforePrompt, 0L, dropped,
                        0, err));
                store.appendEvent(sessionId, "compaction_done",
                        obj("reason", reason, "ok", ok, "ms", ms, "messagesBefore", before,
                                "messagesAfter", after, "promptBefore", beforePrompt,
                                "droppedApprox", dropped));
            } catch (Exception ignore) {
            }
        }
    }

    /**
     * 无摘要服务时的降级：仅落已完成标记 + 续跑提示（机械视图压缩仍每轮生效）。
     */
    private void runCompactionMarker(String sessionId, Task.Compaction c) {
        Message marker = new Message(Ids.next(), Message.Role.USER, null,
                List.of(new Part.CompactionTask(c.auto(), c.overflow(), true, null)), null, null, false,
                System.currentTimeMillis());
        store.appendMessage(sessionId, marker);
        if (c.auto()) {
            String contId = Ids.next();
            store.appendMessage(sessionId, Message.engineUser(contId, EnginePrompts.COMPACT_CONTINUE));
            recordInjection(sessionId, InjectionEvent.TURN_UNKNOWN, "compaction:continue", null, contId,
                    EnginePrompts.COMPACT_CONTINUE);
        }
    }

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
                    obj("turn", turn, "finish", finish, "providerFinish", providerFinish,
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

    private RunResult summarize(Session s, int turns, String stopReason) {
        return new RunResult(turns, stopReason,
                s == null ? 0 : s.totalCost(), s == null ? 0 : s.inputTokens(), s == null ? 0 : s.outputTokens());
    }

    /**
     * 单次 run 的可变状态（执行前 doom_loop 计数 + 审批拒绝标志）。
     * 必须是 per-run 而非实例字段：serve 全局共用一个引擎，一旦 blocked 跨 run 残留，
     * 之后每个会话的每轮都会在第一次工具调用后立刻 break（表现为「模型说要核查，然后没下文」）。
     */
    private static final class RunState {
        /** 空转探测（per-run）：跨 run 保留会让上个会话的失败计数串到下个会话。 */
        final DoomTracker doom = new DoomTracker();
        /** 本 run 内已发生的空转拦停次数，超预算即终止本轮。 */
        int doomDenials;
        volatile boolean blocked;
        volatile boolean autoOffWarned;   // compaction.auto=false 的溢出提示只发一次
        /**
         * doom_loop 被配置放开后跳过了多少次拦停。首条打 warn，之后只累加计数（并写进 trace 属性）：
         * 真在刷循环时这里每轮都命中，全打 warn 会把日志刷没；但一条不发就又回到"防护静默空转没人知道"。
         *
         * <p>用原子类而非裸 int：只读工具走虚拟线程并行执行（{@code executeToolCalls}），
         * 拦停分支对任何工具都可能命中，{@code ++} 会丢计数（丢多了就是一条 warn 都不发）。
         * 既有 {@code doomDenials} 只在 bash 串行路径自增，所以没这个问题，这里不照抄它的写法。
         */
        final java.util.concurrent.atomic.AtomicInteger doomBypassed =
                new java.util.concurrent.atomic.AtomicInteger();
        volatile boolean compactionAbort; // thinking Phase1 触线：本轮作废，回循环顶先压（CTX-03）
        int overflowRecoveries;           // 本 run 内 provider 413 转压缩的已用次数（CTX-02）
        /**
         * 本 run 内因「外力截断」（length / stream-truncated）而自动补发的次数。
         * 必须有上限：每次补发都是一整个请求（本机 max_tokens 上限 32000），
         * 无上限时"被截断"会从"静默停住"变成"空转到 safety cap 烧钱"。
         */
        int truncationResumes;
        /**
         * 本 run 内<b>最近一步</b>的权威收口值，由 {@code streamOnce} 亲自写下。
         *
         * <p>存在的理由：截断检测若只看视图（{@code buildHistory} → {@code HistoryFlattener:75}
         * 会丢弃"无 tool + 文本空 + 无 reasoning"的空壳 assistant），那么"模型一个字都没吐就
         * 被掐流"这种形状会让闸口彻底失明 —— 实测退化为一路重发到 safety_cap(5000) 才停，
         * 每轮最多 32000 output tokens，"有界"承诺直接落空。RunState 是 per-run 新建的
         * （{@code run(...)} 里 {@code new RunState()}），所以这个兜底值不会跨会话串味。
         */
        volatile String lastFinish;
        int turn;                         // 仅观测用：事件/日志带轮次
    }

    private record Call(String callId, String name, String args) {
    }

    public record RunResult(int turns, String stopReason, double totalCost, long inputTokens, long outputTokens) {
    }
}
