package dev.harnessj.engine;

import dev.harnessj.common.InjectionEvent;
import dev.harnessj.common.prompts.EnginePrompts;
import dev.harnessj.context.PromptSizer;
import dev.harnessj.context.SummaryCompactor;
import dev.harnessj.context.TokenRatioEstimator;
import dev.harnessj.ctx.Ctx;
import dev.harnessj.ctx.Span;
import dev.harnessj.event.EventBus;
import dev.harnessj.event.Events;
import dev.harnessj.log.Log;
import dev.harnessj.log.Logs;
import dev.harnessj.schema.Ids;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.Part;
import dev.harnessj.schema.ToolDefinition;
import dev.harnessj.store.SessionStore;
import dev.harnessj.store.Task;

import java.util.List;

/**
 * 压缩任务的<b>入队 / 复测 / 执行</b>（2026-12-23 拆分第六步，从 {@code AgentEngine} 的 E 簇搬出）。
 *
 * <h3>本类解决的两个真问题</h3>
 * <ol>
 *   <li><b>连挤</b>（实测根因）：三个触发点各自 {@code Ids.next()} 入队，而 {@code INSERT OR REPLACE}
 *       是按 taskId 去重（等于不去重）；{@code drain} 又是一次性快照遍历 —— 于是队列里能同时躺着
 *       {@code pre_check} / {@code stream_finish} / {@code provider_413} 三条，
 *       <b>一轮跑三遍完整的 LLM 摘要</b>，后两遍是对已压完的历史再压。
 *       解法两层：入队去重（{@link #request}）+ 执行前复测（{@link #drain} 里的 {@link #stale}）。</li>
 *   <li><b>stale 执行</b>：上一遍压缩已经把窗口压下去了，队列里剩下的任务仍会被无条件执行。
 *       复测走 {@link WindowGauge#measureNow}，口径与发送口径同源（拍板① 第 1 条）。</li>
 * </ol>
 *
 * <h3>为什么是「去重 + 复测」而不是 claim 状态机</h3>
 * claim（PENDING→RUNNING→DONE）保证的是<b>互斥</b>，不是<b>时效</b>，堵不住上面第 2 条；
 * 而且要 {@code Task.Compaction} 变成带状态的持久化实体（改表 + 迁移），
 * 更要紧的是会把「崩溃后遗留任务仍会执行」这条<b>有意设计</b>改掉（见 {@link Task} 类注释）。
 * 本方案零表结构变更、零落库格式变更（{@code c:auto:overflow:reason} 一字未动）。
 *
 * <h3>依赖方向（拆分评估 §D6 硬约束）</h3>
 * 本类<b>不得引用 {@code AgentEngine}</b>。需要引擎能力的三处一律经 {@link Hooks} 反向注入
 * ——手法同 {@code Assemble} 里的 {@code taskTool.bindRunner(engine)}（当年用以破 tools↔engine 环）。
 */
final class CompactionCoordinator {

    /** 压缩专线，沿用搬移前的 logger 名，级别配置（HARNESS_LOG=dev.harnessj.compaction）不变。 */
    private static final Log clog = Logs.get("dev.harnessj.compaction");

    /** 引擎侧能力回调（见类注释的依赖方向约束）。 */
    interface Hooks {
        /**
         * 重算当前投影视图（{@code buildHistory} 的整形链），但<b>不发 {@code Events.ViewShaped}、
         * 不打 view shaped 日志</b> —— 复测是纯读，多一条事件会污染回放与页面（TerminalReporter 在订阅它）。
         *
         * <p>必须是<b>每次调用都重算</b>而非复用本轮开头的快照：同一次 {@link #drain} 里若第一条压缩
         * 真跑过（历史被 prune），第二条的复测拿旧快照必然仍判 OVER → 复测形同不存在，连挤照旧。
         */
        List<Message> view(String sessionId);

        /**
         * 本轮可见工具集。<b>复测必须一起传进 {@link PromptSizer}</b>：
         * 预检那条链算的是 {@code measure(body, visibleTools()).total()}，少算 tools 字符会让
         * 无锚点场景（刚重启 / 刚压完）系统性偏小 → 误判 UNDER → 跳过该压的压缩 → 再吃一次 413。
         * 这正是拍板① 第 1 条要防的"复测说没超、发出去却 413"。
         */
        List<ToolDefinition> visibleTools();

        /** 子智能体派发（属引擎/SubagentLauncher 域，压缩簇只负责"轮到它就调"）。 */
        void runSubtask(Ctx ctx, String sessionId, Task.Subtask st) throws Exception;

        /** 注入记账（属注入治理域，第二阶段才独立成 InjectionGuard，此处先经回调复用引擎实现）。 */
        void recordInjection(String sessionId, int turn, String kind, String tool, String messageId, String text);
    }

    private final SessionStore store;
    private final EventBus bus;
    private final WindowGauge gauge;
    private final EngineConfig config;
    /** 摘要轨服务；null = 只落 marker（机械视图压缩仍每轮生效）。 */
    private final SummaryCompactor.CompactionService service;
    private final Hooks hooks;

    CompactionCoordinator(SessionStore store, EventBus bus, WindowGauge gauge, EngineConfig config,
                          SummaryCompactor.CompactionService service, Hooks hooks) {
        this.store = store;
        this.bus = bus;
        this.gauge = gauge;
        this.config = config;
        this.service = service;
        this.hooks = hooks;
    }

    // ------------------------------------------------------------------
    //  入队（含去重）
    // ------------------------------------------------------------------

    /**
     * 压缩触发点归一（轮前预检 / 流内触线 / 手动）：事件 + 日志 + 任务入队一处收口。
     * 观测写失败绝不阻断主循环。
     *
     * <p><b>入队去重（点3 定案：按 auto 归并）</b>：队列里已有同 {@code auto} 的 pending 压缩就不再入。
     * 刻意<b>不按 reason 归并</b> —— 三个触发点的 reason 本就不同，按 reason 等于没去重。
     * 也刻意<b>不做"全局只留一条"</b>：那会让手动 {@code /compact}（auto=false）被自动任务挤掉，
     * 违反"手动永不判 stale"的既定语义。
     *
     * <p><b>被吞掉那条的 reason 必须留痕</b>（日志 + 事件）：{@code pre_check}（预测）与
     * {@code provider_413}（provider 实测硬证据）归并成一条时，若不打这行，事后只看
     * {@code compaction_start} 会以为"本轮只发生过一次预测性触线"，真实溢出证据被静默吸收 ——
     * 与当年 doom 拦停被 grant 长期放开却一条日志都没有（防护静默空转无人察觉）同属一类病。
     */
    void request(Ctx ctx, String sessionId, String reason, boolean auto, boolean overflow,
                 Message.Usage usage, long deltaChars, int turn) {
        for (Task t : store.peekTasks(sessionId)) {
            if (t instanceof Task.Compaction c && c.auto() == auto) {
                clog.session(sessionId).with("reason", reason)
                        .info("入队去重：已有同 auto={} 的 pending 压缩(taskId={} reason={})，本次 {} 不重复入队",
                                auto, c.taskId(), c.reason(), reason);
                try {
                    store.appendEvent(sessionId, "compaction_dedup",
                            EngineSupport.obj("reason", reason, "auto", auto, "pendingReason", c.reason(),
                                    "turn", turn));
                } catch (Exception ignore) {
                }
                return;
            }
        }

        TokenRatioEstimator est = gauge.ratio(sessionId);
        long prompt = usage == null ? 0L : usage.promptTokens();
        long rawExtra = est.estTokens(deltaChars);
        long extra = est.estDeltaWithMargin(deltaChars);
        long wm = gauge.watermark(sessionId);
        int messages = store.workingMemory(sessionId).size();
        Log l = clog.session(sessionId).with("turn", turn).with("reason", reason);
        l.info("trigger prompt={} deltaChars={} extra={} estimated={} watermark={} ratio={} messages={} auto={} overflow={}",
                prompt, deltaChars, extra, prompt + rawExtra, wm, est.ratio(), messages, auto, overflow);
        try {
            bus.publish(new Events.CompactionStarted(sessionId, reason, auto, overflow, turn, prompt, wm,
                    est.ratio(), messages));
            store.appendEvent(sessionId, "compaction_start",
                    EngineSupport.obj("reason", reason, "auto", auto, "overflow", overflow, "turn", turn,
                            "prompt", prompt, "deltaChars", deltaChars, "extra", extra,
                            "estimated", prompt + rawExtra, "watermark", wm, "ratio", est.ratio(),
                            "messages", messages));
        } catch (Exception ignore) {
        }
        store.enqueueTask(sessionId, new Task.Compaction(Ids.next(), auto, overflow, reason));
    }

    // ------------------------------------------------------------------
    //  出队执行（含复测）
    // ------------------------------------------------------------------

    /**
     * 处理本轮取到的任务快照。
     *
     * <p>{@code ctx.checkCancelled()} 在每条任务前查：取消时直接抛出、<b>不标 DONE</b>，
     * 任务留在持久化队列里，下次 run 顶上还会重放（与搬移前的恢复语义一致）。
     *
     * <p>{@code completeTask} 刻意放在执行<b>之后</b>：这就是"崩溃后仍会执行"的由来，勿先出队再执行。
     *
     * <p><b>返回值 = 本轮压缩是否真的把投影降下来</b>（CTX-09 stall 保护的输入）：
     * 在每条压缩任务前后各取一次同源纯读视图（{@link Hooks#view}），比字符量。
     * 用字符量而非条数 —— 压缩要 +2~3 条残骸（marker/summary/续跑提示），条数判收益必假阴性；
     * 且"裁掉一条 300KB 的 observation、补上三条小残骸"是真收益，条数上只体现为 -1。
     * 无压缩任务被执行的轮次一律返回 {@code true}（不构成"无收益"证据，不该累加 stall）。
     */
    boolean drain(Ctx ctx, String sessionId, List<Task> tasks) throws Exception {
        boolean anyCompaction = false;
        boolean gained = false;
        for (Task t : tasks) {
            ctx.checkCancelled();
            if (t instanceof Task.Compaction c) {
                anyCompaction = true;
                if (stale(sessionId, c)) {
                    skipped(sessionId, c);
                    gained = true;          // 复测已回落＝水位确实降了，算收益
                } else {
                    int before = viewChars(sessionId);
                    run(ctx, sessionId, c);
                    int after = viewChars(sessionId);
                    // 严格"变小才算收益"：压缩必然新增 marker/summary/续跑提示，
                    // 若裁掉的量抵不上这几条，投影没真正降下来 —— 正是无收益，不该放行。
                    if (after < before) gained = true;
                    else noteNoGain(sessionId, c, before, after);
                }
            } else if (t instanceof Task.Subtask st) {
                hooks.runSubtask(ctx, sessionId, st);
            }
            store.completeTask(sessionId, EngineSupport.taskIdOf(t));
        }
        return !anyCompaction || gained;
    }

    /** 同源视图字符量（与发送/计量同一投影，纯读不发事件）。 */
    private int viewChars(String sessionId) {
        int sum = 0;
        for (Message m : hooks.view(sessionId)) sum += PromptSizer.messageChars(m);
        return sum;
    }

    /** 无收益留痕（CTX-09）：这是"压缩做了但没用"的唯一事后证据，不记就只能靠复现。 */
    private void noteNoGain(String sessionId, Task.Compaction c, int before, int after) {
        clog.session(sessionId).with("reason", c.reason())
                .warn("压缩未降低投影 chars {}→{} taskId={}", before, after, c.taskId());
        try {
            store.appendEvent(sessionId, "compaction_no_gain",
                    EngineSupport.obj("reason", c.reason(), "auto", c.auto(), "taskId", c.taskId(),
                            "charsBefore", before, "charsAfter", after));
        } catch (Exception ignore) {
        }
    }

    /**
     * 执行前复测：当前视图的水位是否还在线上。
     *
     * <p><b>口径同源（拍板① 第 1 条）</b>：body 取自 {@link Hooks#view}（与发送同一次投影），
     * tools 取自 {@link Hooks#visibleTools}（与预检同一估算式）。两者任一不符，复测就失去意义
     * —— <b>seq 水位也救不了口径不一致</b>。
     *
     * <p><b>只复 {@code pre_check} 这一条预测性触线</b>（且 {@code overflow=false}）。
     * 理由与范围见方法内注释 —— 判据刻意用 {@code reason + overflow} 双条件而非只认 reason，
     * 是为了让"以后新增的实测型触发"默认落在<b>不复测</b>的安全一侧（宁可多压不可漏压）。
     *
     * <p><b>UNKNOWN（窗口未声明）→ 不 stale</b>：保守放行，宁可多压一次，
     * 不可悄悄丢掉一次合法压缩（拍板① 第 2 条）。
     */
    private boolean stale(String sessionId, Task.Compaction c) {
        // 复测只针对"预测性触线"：pre_check 是发送前的估算，可能因为别的原因已经不再超线。
        // 其余三类都是<b>硬证据</b>或<b>明确意愿</b>，一律不得被估算推翻（实测过误杀：
        // thinking Phase1 触线走 stream_finish，复测判 UNDER 会把那次必要压缩整个丢掉，
        // 页面显示已压而 provider 下轮照样 413）：
        //   stream_finish  —— overflow=true，由 needsCompaction 置位，即流内实测 usage 已超线；
        //   provider_413   —— overflow=true，provider 实测报溢出，DEF_OVERFLOW_RECOVERY_LIMIT=1，吞一次即整轮失败；
        //   manual         —— 用户明确点了 /compact；
        //   restart        —— 重启遗留任务，锚点与基线都不可信（崩溃后仍要执行是 Task 的既定语义）。
        if (!"pre_check".equals(c.reason()) || c.overflow()) return false;
        List<Message> view = hooks.view(sessionId);
        Message anchor = HistoryView.anchorOf(view);
        long fallback = PromptSizer.measure(view, hooks.visibleTools()).total();
        WindowGauge.GaugeState s = gauge.measureNow(sessionId, view, anchor, fallback);
        clog.session(sessionId).with("reason", c.reason())
                .info("复测 state={} visible={} anchor={}", s, view.size(),
                        anchor == null ? "无" : anchor.id());
        return s.staleToCompact();
    }

    /**
     * 复测判 stale：留痕后照常出队（不重入队 —— 重入队会让这条每轮都撞上）。
     *
     * <p>事件类型用<b>新名</b> {@code compaction_stale_skip}，不复用既有的 {@code compaction_skip}：
     * 后者是 {@code compaction.auto=false} 的留痕（见 {@code loop} 的 auto_off 分支），
     * 两者混进一个 type，"SKIPPED 是否明显偏高"这个判据就被 auto_off 的样本污染了
     * （而该判据正是决定"要不要回补 seq"的唯一依据）。
     */
    private void skipped(String sessionId, Task.Compaction c) {
        clog.session(sessionId).with("reason", c.reason())
                .info("SKIPPED 复测水位已回落，跳过这次重复压缩 taskId={}", c.taskId());
        try {
            // EXECUTED(run) / SKIPPED(本方法) 两计数是拍板① 里"要不要回补 seq 判据"的唯一依据。
            store.appendEvent(sessionId, "compaction_stale_skip",
                    EngineSupport.obj("reason", c.reason(), "auto", c.auto(), "why", "recheck_under",
                            "taskId", c.taskId()));
        } catch (Exception ignore) {
        }
    }

    // ------------------------------------------------------------------
    //  摘要轨执行（搬移自 AgentEngine，span / 事件 / 日志逐字未改）
    // ------------------------------------------------------------------

    /**
     * 摘要轨执行：挂 Compaction span（Tracer 零改动即进 trace JSON）+ 耗时 + 前后消息量事件。
     * 细节决策（tailBudget/tailStart/headChars）由 harness-context 的专线日志给出，这里不重复。
     */
    private void run(Ctx ctx, String sessionId, Task.Compaction c) throws Exception {
        String reason = c.reason() == null ? "restart" : c.reason();
        int before = store.messages(sessionId).size();
        Message.Usage last = gauge.lastMeasuredUsage(sessionId);
        long beforePrompt = c.taskId() != null && last != null ? last.promptTokens() : 0L;
        Ctx cctx = Span.start(ctx, "Compaction");
        Span cs = cctx.get(Ctx.SPAN_KEY, Span.class);
        long t0 = System.nanoTime();
        boolean ok = false;
        String err = null;
        try {
            if (service != null) {
                service.compact(cctx, sessionId, c);   // LLM 语义摘要轨。[F-24]
            } else {
                marker(sessionId, c);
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
                        service != null ? "llm-summary" : "marker-only");
            } else {
                l.error("failed ms={} mode={} error={}", ms, service != null ? "llm-summary" : "marker-only",
                        dev.harnessj.log.Redaction.truncate(err, 200));
            }
            try {
                bus.publish(new Events.CompactionFinished(sessionId, reason, ok, ms, beforePrompt, 0L, dropped,
                        0, err));
                store.appendEvent(sessionId, "compaction_done",
                        EngineSupport.obj("reason", reason, "ok", ok, "ms", ms, "messagesBefore", before,
                                "messagesAfter", after, "promptBefore", beforePrompt,
                                "droppedApprox", dropped));
            } catch (Exception ignore) {
            }
        }
    }

    /**
     * 无摘要服务时的降级：仅落已完成标记 + 续跑提示（机械视图压缩仍每轮生效）。
     */
    private void marker(String sessionId, Task.Compaction c) {
        Message marker = new Message(Ids.next(), Message.Role.USER, null,
                List.of(new Part.CompactionTask(c.auto(), c.overflow(), true, null)), null, null, false,
                System.currentTimeMillis());
        store.appendMessage(sessionId, marker);
        if (c.auto()) {
            String contId = Ids.next();
            store.appendMessage(sessionId, Message.engineUser(contId, EnginePrompts.COMPACT_CONTINUE));
            hooks.recordInjection(sessionId, InjectionEvent.TURN_UNKNOWN, "compaction:continue", null, contId,
                    EnginePrompts.COMPACT_CONTINUE);
        }
    }
}
