package dev.harnessj.engine;

import dev.harnessj.context.ContextMeter;
import dev.harnessj.context.PromptSizer;
import dev.harnessj.context.TokenRatioEstimator;
import dev.harnessj.ctx.Ctx;
import dev.harnessj.ctx.Span;
import dev.harnessj.event.EventBus;
import dev.harnessj.event.Events;
import dev.harnessj.log.Log;
import dev.harnessj.log.Logs;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.ModelLimit;
import dev.harnessj.store.SessionStore;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 上下文窗口的<b>计量与观测</b>（2026-12-22 拆分第四步，从 {@code AgentEngine} 的 D 簇搬出）。
 *
 * <h3>为什么它必须是有状态的、且必须是引擎级单例</h3>
 * 本类持有两个 per-session 缓存。它们的真源与生命周期<b>不同</b>，是本类最容易被误解的地方：
 * <ul>
 *   <li>{@link #tokenRatios} —— 动态密度累计态，真源在 {@code session.ratio_st/ratio_sc}
 *       （{@code SqliteSessionStore} 按 sessionId 存）。缓存只是水合视图，
 *       <b>重启不回落冷启动</b>是设计意图，误清 = 每次重跑都要重新采样若干轮才可信。</li>
 *   <li>{@link #limitOverrides} —— provider 报溢出后的窗口实测回落（CTX-04），
 *       <b>刻意不落库</b>：它是"进程内、按 sessionId 的会话级安全阀"，
 *       {@code context_limit_adjusted} 事件<b>只是观测留痕，不用于重启重建</b>。
 *       重启后窗口回到装配基线是设计意图（压力被压缩掉之后窗口自愈回基线；
 *       若持久化，一次瞬时溢出会把会话永久锁死在小窗口，且因事件与内存两套真源分家而不可解释）。
 *       代价显式承认：<b>重启后若真溢出仍在，首次是"反应式"（再吃一次 413 才重新下调），不是预测式</b>
 *       —— 这是刻意接受的成本，不是缺陷，不要"顺手补个持久化"。</li>
 * </ul>
 * 两者都<b>按 sessionId 索引，不用 runId</b>：真源就是 sessionId（key 粒度不一致会让重启水合错位）。
 * 共享的是<b>实例</b>，不是条目 —— 子引擎复用同一个 Gauge，但子会话有自己的 sid，
 * 因此父子计量天然隔离（拍板① 定案：<b>独立计量 + 父侧记账</b>，
 * 父侧累加由 {@code AgentEngine.runSubagent} 的 {@code store.addUsage(parent, ...)} 负责，
 * 本类不参与子的压缩决策）。
 *
 * <h3>并发</h3>
 * serve 下同一引擎实例可被多个会话并发调用。缓存读写全走 {@code ConcurrentHashMap} 的原子方法，
 * <b>禁止"读-改-写"</b>。唯一的真临界区是 {@link #sample}：{@link TokenRatioEstimator} 是可变对象，
 * {@code sample()} 就地改累计态，必须与紧随其后的 {@code saveRatioState} 原子配对，
 * 否则并发写会把持久化态写成与内存不一致的中间值。
 *
 * <h3>与 {@link HistoryView} 的分工（口径同源，拍板① 第 1 条）</h3>
 * "怎么数消息"（normalize / 锚点选择）属视图；"数出来算不算超"属本类。
 * 因此本类<b>不自己取历史</b>：body 一律由调用方（引擎）从 {@code buildHistory} →
 * {@code HistoryView.normalize} 那条链上拿好后传进来 —— 复测口径与发送口径必须是同一次投影的结果，
 * 各自再数一遍必然分家（出现"复测说没超、发出去却 413"或反之）。
 */
final class WindowGauge {

    /** 压缩专线，沿用搬移前的 logger 名，日志/级别配置（HARNESS_LOG=dev.harnessj.compaction）不变。 */
    private static final Log clog = Logs.get("dev.harnessj.compaction");

    /**
     * 复测三态（拍板① 定稿；2026-12-23 随 measureNow 口径纠偏修订）。
     *
     * <p>{@link #UNKNOWN} 的语义<b>不是"没超"</b>，也绝不能映射成"跳过压缩"。
     * 触发条件只剩一种：<b>窗口未声明</b>（usableBase=0 → 水位=MAX → known=false）。
     * "无实测锚点"不再是 UNKNOWN —— 那和主循环预检一样走整段密度估算（见
     * {@link WindowGauge#measureNow}）。UNKNOWN 一律按 {@code stale()==false} 保守放行
     * —— 宁可多压一次，不可悄悄丢掉一次合法压缩。
     */
    enum GaugeState {
        /** 触线：仍需压缩。 */
        OVER,
        /** 已回落到水位以下。 */
        UNDER,
        /** 窗口未声明（usableBase=0，水位无从算起），判不了 —— 调用方须按"放行"处理。 */
        UNKNOWN;

        /** 压缩复测：只有明确 UNDER 才算 stale。UNKNOWN 一律放行（见 {@link #UNKNOWN}）。 */
        public boolean staleToCompact() {
            return this == UNDER;
        }
    }

    private final SessionStore store;
    private final EventBus bus;
    private final EngineConfig config;
    private final Map<String, TokenRatioEstimator> tokenRatios = new ConcurrentHashMap<>();
    /** per-session 窗口实测回落（CTX-04）：serve 多会话共用引擎，必须按会话隔离。 */
    private final Map<String, ModelLimit> limitOverrides = new ConcurrentHashMap<>();

    WindowGauge(SessionStore store, EventBus bus, EngineConfig config) {
        this.store = store;
        this.bus = bus;
        this.config = config;
    }

    // ------------------------------------------------------------------
    //  缓存
    // ------------------------------------------------------------------

    /**
     * 会话删除时清缓存（拆分评估 §D1③ / 拍板②）。
     *
     * <p><b>两个 Map 都在这里清，但理由相反，别写成"都因为重启清"这种含糊话</b>：
     * <ul>
     *   <li>{@code tokenRatios}：有持久化真源，所以<b>只有</b>会话真被删除时才该清 ——
     *       run 结束就清会废掉"重启不回落冷启动"；</li>
     *   <li>{@code limitOverrides}：<b>无真源</b>，不清就是纯泄漏，故它的唯一清理点就是这里。</li>
     * </ul>
     *
     * <p>清理时机 = <b>会话生命周期，不是 run 生命周期</b>。唯一例外是子会话：
     * 子会话没有删除路径（{@code sub-*} 全工程无人清），而它的生命周期恰好等于一次子 run，
     * 所以由 {@code AgentEngine.runSubagent} 在子 run 的 finally 里调本方法。
     * 该 finally 只对"会话 == 本次 run"这一等式成立时可用，<b>不要照抄到父路径</b>。
     *
     * <p>暂不做 LRU/expireAfterAccess：工程内无 caffeine（guava 只随飞书外挂 jar，不能当编译依赖），
     * 手写 accessOrder LRU 又要引锁。真出现量级问题再补，届时先加条目数告警。
     */
    void evict(String sessionId) {
        if (sessionId == null) return;
        tokenRatios.remove(sessionId);
        limitOverrides.remove(sessionId);
    }

    /**
     * 取本会话的动态密度估算器：内存缓存，缺省从 store 的 session meta 水合，冷启动兜底。
     */
    TokenRatioEstimator ratio(String sessionId) {
        return tokenRatios.computeIfAbsent(sessionId, id -> {
            double[] st = store.loadRatioState(id);
            return st == null ? TokenRatioEstimator.coldStart() : new TokenRatioEstimator(st[0], st[1]);
        });
    }

    /**
     * 用本次请求的真实 prompt tokens / body 文本量喂一个样本；有效即落盘。
     *
     * <p>{@code synchronized (est)}：{@link TokenRatioEstimator} 是可变对象，
     * "改内存累计态"与"写持久化态"必须原子配对（见类注释的并发段）。
     */
    void sample(String sessionId, long promptChars, Message.Usage usage) {
        if (usage == null) return;
        TokenRatioEstimator est = ratio(sessionId);
        synchronized (est) {
            if (est.sample(promptChars, usage.promptTokens())) {
                store.saveRatioState(sessionId, est.sTokens(), est.sChars());
            }
        }
    }

    // ------------------------------------------------------------------
    //  生效窗口 / 水位
    // ------------------------------------------------------------------

    /** 生效窗口（CTX-04）：优先取本会话实测回落值，缺省用装配声明值。判定/观测/三轨预算统一走它。 */
    ModelLimit limit(String sessionId) {
        return limitOverrides.getOrDefault(sessionId, config.limit());
    }

    /** 生效水位线（观测统一口径：日志/事件与判定同源，不在别处再算一遍）。 */
    long watermark(String sessionId) {
        ModelLimit l = limit(sessionId);
        return dev.harnessj.context.Overflow.usableTokens(l, l.maxOutputTokens(),
                config.compaction().reservedTokens(), config.compaction().threshold());
    }

    /**
     * provider 报溢出后的窗口实测回落（CTX-04）：把本会话 usable 基数下调到最近实测 prompt×1.1
     * （无实测则不臆测窗口，交由反应式压缩兜底）。WARN + 落事件，不静默。
     *
     * <p>写入用 {@code merge} 而非 {@code put}：本方法只会<b>调低</b>窗口（{@code adjusted>=cur.context()}
     * 时已提前 return），merge 取小者与原语义等价，但把"读旧值-比较-写"压成一次原子操作，
     * 并发溢出时不会互相覆盖成较大的那个。
     */
    void onProviderOverflow(String sessionId) {
        Message.Usage last = lastMeasuredUsage(sessionId);
        if (last == null) return;
        ModelLimit cur = limit(sessionId);
        long adjusted = (long) (last.promptTokens() * 1.1);
        if (adjusted <= 0 || adjusted >= cur.context()) return;
        limitOverrides.merge(sessionId, new ModelLimit((int) adjusted, cur.input(), cur.output()),
                (oldV, newV) -> newV.context() < oldV.context() ? newV : oldV);
        clog.session(sessionId).warn("上下文窗口实测回落 context={}→{} measuredPrompt={}（provider 报溢出，CTX-04）",
                cur.context(), adjusted, last.promptTokens());
        try {
            store.appendEvent(sessionId, "context_limit_adjusted",
                    EngineSupport.obj("from", cur.context(), "to", adjusted, "measuredPrompt", last.promptTokens()));
        } catch (Exception ignore) {
            // 观测失败绝不阻断主循环
        }
    }

    /** 会话最后一次实测 usage（有 store I/O，故与 {@link HistoryView#anchorOf} 刻意分名）。 */
    Message.Usage lastMeasuredUsage(String sessionId) {
        List<Message> all = store.messages(sessionId);
        for (int i = all.size() - 1; i >= 0; i--) {
            if (all.get(i).usage() != null) return all.get(i).usage();
        }
        return null;
    }

    // ------------------------------------------------------------------
    //  复测（压缩执行前的乐观锁二次校验）
    // ------------------------------------------------------------------

    /**
     * 在<b>调用方给定的视图</b>上复测一帧水位。供压缩执行前二次校验用（拆分评估 §P1）。
     *
     * <p>成立前提（勿改成"自己再去取历史"）：{@code body} 必须是
     * {@code buildHistory → HistoryView.normalize} 那条链的产物 —— 与真正发给 provider 的
     * body 同源。口径一分家，复测结论就失去意义，seq 水位也救不回来。
     *
     * <p><b>判定规则与主循环预检（{@code loop} 的 pre_check 分支）逐字同规则</b>
     * （拍板① 第 1 条；2026-12-23 纠偏）：
     * <ul>
     *   <li>有锚点 → {@code deltaSince(body, anchor)}；</li>
     *   <li>无锚点 → <b>不是"判不了"</b>，而是与预检一样整段（含 tools）按密度估：
     *       估算值由调用方算好经 {@code fallbackDeltaChars} 传入（Gauge 不读 registry，§D3 收口规矩）。
     *       早期版本在这里直接返回 UNKNOWN，导致"刚重启 + 历史其实很短"时白白执行一次 LLM 摘要，
     *       且与预检/发送两处口径分家 —— 已修正，别再改回去；</li>
     *   <li>真正的 UNKNOWN 只剩一种：<b>窗口未声明</b>（limit 无 context/input，usableBase=0 →
     *       水位=Long.MAX_VALUE，known=false）。此时"没超"不可信，按放行压缩处理
     *       （{@code staleToCompact()==false}，宁可多压一次）。</li>
     * </ul>
     *
     * <p>之所以复测有效：它是<b>从当前工作内存重估</b>（{@code ratio()} × 现有 body 文本量），
     * 不是缓存的"已用值"；前一次压缩的 prune 把历史砍掉后 body 文本量随之下降，
     * 这里立刻测到回落 → 判 UNDER → 后续同类 pending 压缩可被 skip。
     *
     * @param anchorMsg          由调用方用 {@link HistoryView#anchorOf} 在同一 body 上取得（保证同视图）。
     *                           传<b>消息</b>而非 usage：增量要按锚点之后的内容算（{@code deltaSince}），
     *                           只有 Message 才带 id/顺序信息。
     * @param fallbackDeltaChars anchorMsg==null 时的整段估算（与预检同式：
     *                           {@code PromptSizer.measure(body, visibleTools()).total()}）
     */
    GaugeState measureNow(String sessionId, List<Message> body, Message anchorMsg, long fallbackDeltaChars) {
        long deltaChars = anchorMsg == null ? fallbackDeltaChars : PromptSizer.deltaSince(body, anchorMsg);
        ContextMeter.Snapshot snap = ContextMeter.measure(anchorMsg == null ? null : anchorMsg.usage(),
                deltaChars, ratio(sessionId), limit(sessionId), config.compaction().reservedTokens(),
                config.compaction().threshold(), body.size());
        if (!snap.known()) return GaugeState.UNKNOWN;   // 窗口未声明：判不了，交调用方保守放行
        return snap.overWatermark() ? GaugeState.OVER : GaugeState.UNDER;
    }

    // ------------------------------------------------------------------
    //  观测发射（搬移自 AgentEngine，三通道语义与 payload 逐字未改）
    // ------------------------------------------------------------------

    /**
     * prompt 三段体积（字符）+ 当前动态密度（无余量原值）→ 事件 + event 表，供"该砍哪块"排障。
     */
    void publishBudget(String sessionId, PromptSizer.Budget b, int messages, TokenRatioEstimator est) {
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
    void logOverflowCheck(String sessionId, ContextMeter.Snapshot snap, int turn) {
        try {
            store.appendEvent(sessionId, "overflow_check",
                    EngineSupport.obj("anchorTokens", snap.anchorTokens(), "deltaChars", snap.deltaChars(),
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
     * 上下文窗口快照发射（每步两帧：pre_request 预测 / measured 实测）。三通道：
     * 事件流（SSE → 页面实时仪表）、{@code event} 表（刷新/回放经 {@code /api/stats} 读回）、
     * 当前 Span（单次 run 的耗时树上可见窗口）。数值口径全部出自 {@link ContextMeter}，
     * 页面只做除法与上色——不在前端复现判定逻辑。
     *
     * <p>与 {@code overflow_check}（判定过程留痕）分工不同：本节点是"当前状态"，那条是"为什么判成/没判成"。
     */
    void emit(Ctx ctx, String sessionId, String phase, int turn,
              Message.Usage anchor, long deltaChars, int messages) {
        try {
            ContextMeter.Snapshot s = ContextMeter.measure(anchor, deltaChars, ratio(sessionId), limit(sessionId),
                    config.compaction().reservedTokens(), config.compaction().threshold(), messages);
            bus.publish(new Events.ContextWindow(sessionId, phase, turn, s.anchorTokens(), s.deltaChars(),
                    s.delta(), s.used(), s.guarded(), s.limit(), s.watermark(), s.known(), s.estimated(),
                    s.messages(), s.ratio()));
            // 键名与 SSE 事件字段严格一致：前端同一套渲染吃两条来源（实时事件 / /api/stats 读回）。
            store.appendEvent(sessionId, "context_window",
                    EngineSupport.obj("phase", phase, "turn", turn, "anchorTokens", s.anchorTokens(),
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
}
