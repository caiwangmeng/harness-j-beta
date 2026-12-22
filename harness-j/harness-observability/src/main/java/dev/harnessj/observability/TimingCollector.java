package dev.harnessj.observability;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.harnessj.common.EngineDefaults;
import dev.harnessj.common.StoreDefaults;
import dev.harnessj.event.EventBus;
import dev.harnessj.event.Events;
import dev.harnessj.store.SessionStore;
import dev.harnessj.tool.ToolMiddleware;
import dev.harnessj.tool.ToolOutput;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 计时采集器（横切）：工具单次耗时、运行中心跳、一次提问的耗时分解。核心链路不感知它的存在。
 *
 * <p><b>为什么放 observability</b>：它同时是 {@link ToolMiddleware}（拿工具真实执行区间）与
 * {@link EventBus} 订阅者（拿 run 边界与人工挂起），而这两侧的业务代码都不该知道"有人在计时"。
 * 同模块的 {@link CostTracker} 就是这个形状的先例。
 *
 * <h2>三个数的口径（页面靠它们回答"要不要手工终止"）</h2>
 * <ul>
 *   <li><b>{@code toolMs}</b> —— {@code tool.execute} 的真实执行区间，由 {@code ToolRegistry} 用
 *       {@code nanoTime} 实测后经 {@code after} 传入。<b>刻意不由采集器自己在 before/after 之间配对</b>：
 *       被别的中间件拦截时 after 不会触发，配对表就留下一条永不回收的记录。</li>
 *   <li><b>{@code waitMs}</b> —— 人工挂起（审批 + 提问）从询问到收齐/超时的墙钟，取挂起区间的
 *       <b>并集</b>：并发批可能同时挂着两个审批，相加会虚高。</li>
 *   <li><b>{@code modelMs}</b> = {@code totalMs - toolMs - waitMs} 的<b>残差</b>。不去精确累加每次
 *       LLM 耗时（那要改 CostTracker 的构造与注入路径）；残差在数值上等于"模型推理 + 引擎自身开销"，
 *       对"是不是在空想"的判断已足够。</li>
 * </ul>
 *
 * <h2>两处必须扣掉的重叠，否则三项相加会超过总时长</h2>
 * <ol>
 *   <li><b>execute 内部的审批</b>：{@code web_fetch}/{@code task} 是在 {@code tool.execute} <b>里面</b>
 *       弹审批的，那段人工等待同时落在工具区间与挂起区间。故 {@code toolMs} 按区间求交扣除与
 *       {@code waitMs} 的重叠部分（引擎侧的审批发生在 execute 之前，天然不重叠）。</li>
 *   <li><b>子智能体的嵌套</b>：{@code task} 的 {@code execMs} 已经覆盖子智能体的全部墙钟。所以
 *       子会话的工具耗时<b>只进分布统计（byTool / 最慢调用），不进 toolMs 求和</b>；子会话的
 *       {@code RunStarted/RunDone} 也不参与父聚合的生命周期 —— 否则子的 RunDone 会提前把父的
 *       计时截断。</li>
 * </ol>
 *
 * <h2>子会话归并的learn时机</h2>
 * 父子关系靠 {@link Events.SubagentStarted} 显式建立：子会话 id 是 {@code runSubagent} 内部临时生成的，
 * {@code task} 工具的 {@code before} 切面跑在它<b>之前</b>，那一刻采集器无从得知会出现哪个子会话；
 * 等子会话里的工具开始执行才学到映射，又晚于子会话内的第一次审批。只有引擎知道这件事，故由引擎广播。
 *
 * <p>另注：{@code sub-} 前缀只作**最后兜底**（事件乱序/丢失时仍能把子归到"某个桶"而不是丢数据），
 * 不作为主判据 —— 前缀是引擎实现细节，改名就会静默失效。
 *
 * <h2>落库</h2>
 * {@code event} 表追加 {@code tool_timing} / {@code run_timing} 两类事件，payload 自带时间戳，
 * 故不依赖表列差异、也不给 session 表加冗余列（省一次 migrate 与历史回填）。跨重启的累计由
 * {@link #summary} 现算：几百条 × 百来字节的读取，比"加列 + 保证与事件表一致"便宜得多。
 *
 * <p><b>故障隔离</b>：所有对外回调都吞异常。计时失败宁可没数，不能改变工具结果、不能打断本轮 run。
 */
public final class TimingCollector implements ToolMiddleware, AutoCloseable {

    private static final dev.harnessj.log.Log log = dev.harnessj.log.Logs.get(TimingCollector.class);
    private static final ObjectMapper M = new ObjectMapper();

    /** 落库事件类型（{@code event.type} 列）。 */
    public static final String EV_TOOL = "tool_timing";
    public static final String EV_RUN = "run_timing";

    /**
     * 心跳起表阈值：工具跑过这个时长才开始每秒推 {@link Events.ToolTick}。
     *
     * <p>不给 0 是因为 SSE 是广播队列且有容量上限（满了 {@code offer} 直接丢）：一次长任务里
     * read_file/grep 这类几十毫秒的调用占九成，每个都发心跳会把 TextDelta 挤掉。
     */
    public static final long DEF_TICK_AFTER_MS = 3000L;
    /** 心跳间隔。1s 已够"人工决定要不要停"的决策节奏，再快只是刷流量。 */
    public static final long DEF_TICK_INTERVAL_MS = 1000L;
    /** 单 run 保留的区间条数上限（超限丢最旧）：防超长会话把堆吃光。 */
    static final int MAX_INTERVALS = 4000;
    /** in-flight 兜底 TTL：after 因极端路径没回调时靠它回收，不让 Map 单调增。 */
    static final long DEF_INFLIGHT_TTL_MS = 30 * 60 * 1000L;
    /** 挂起区间同样设上限（审批/提问数量在异常 run 里可能很多）。 */
    static final int MAX_WAITS = 2000;
    /**
     * 回查明细的条数上限（{@code summary} 的 {@code tools}/{@code runs} 两个数组）。
     *
     * <p>存在是因为历史工具耗时<b>只能</b>从计时事件按 callId 回查：{@code ToolState.Completed}
     * 落成时把 {@code Running.startedAt} 顶掉了，只剩一个 {@code completedAt}，消息本身推不出"跑了多久"
     * （见 {@code AgentEngine#withToolState}）。要改数据模型得动 Part 记录与十几处构造点，
     * 而这里读几百条就有同样答案 —— 故取明细回查而不是改核心。
     *
     * <p>上限按"够刷回当前可见页"定：一页 8 轮、每轮几十次调用，300 条已远超实际需要；
     * 再早的卡片就不显示耗时（不是错误，只是没数），避免把接口撑成几百 KB。
     */
    static final int DEF_DETAIL_MAX = 300;
    static final int DEF_RUN_DETAIL_MAX = 40;
    /**
     * 收尾封存（{@link #sealUnfinished}）的单次条数上限。
     *
     * <p>正常进程只有个位数 run 现场（serve 并发会话数），取 64 是给"跑了很久且大量 run 都没发
     * RunDone"的异常残留留余量，同时保证这段序列化不会吃光
     * {@code FlushDefaults.DEF_EXIT_BUDGET_MS}。真超了就打一条 WARN 说明还剩多少。
     */
    static final int DEF_SEAL_MAX = 64;

    private final EventBus bus;
    private final SessionStore store;
    private final long tickAfterMs;

    /** key = {@code sessionId|callId}。并发批（虚拟线程）下必须按 callId 定位，按工具名必然串数据。 */
    private final Map<String, Flight> inFlight = new ConcurrentHashMap<>();
    /** 真实 run 的现场，key = 发起 run 的会话（子会话不入这张表，见类注释）。 */
    private final Map<String, RunAgg> runs = new ConcurrentHashMap<>();
    /** 子会话 → 父会话（由 {@link Events.SubagentStarted} 建立，父 run 收尾时清理）。 */
    private final Map<String, String> subParent = new ConcurrentHashMap<>();
    private final ScheduledExecutorService ticker;

    public TimingCollector(EventBus bus, SessionStore store) {
        this(bus, store, DEF_TICK_AFTER_MS);
    }

    public TimingCollector(EventBus bus, SessionStore store, long tickAfterMs) {
        this.bus = bus;
        this.store = store;
        this.tickAfterMs = tickAfterMs > 0 ? tickAfterMs : DEF_TICK_AFTER_MS;
        this.ticker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "harness-timing-tick");
            t.setDaemon(true);   // 别让定时器把 JVM 挂住不退
            return t;
        });
        this.ticker.scheduleWithFixedDelay(this::tickSafely,
                DEF_TICK_INTERVAL_MS, DEF_TICK_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    /**
     * 挂到事件总线。装配时调用一次（重复 attach 会重复计 run 边界）。
     */
    public TimingCollector attach() {
        bus.subscribeAll(e -> {
            try {
                onEvent(e);
            } catch (Throwable bad) {
                log.debug("计时事件处理失败 " + e.getClass().getSimpleName() + "：" + bad);
            }
        });
        return this;
    }

    // ---- 中间件切面 ----

    @Override
    public Optional<ToolOutput> before(Call call, JsonNode args, Path workDir) {
        // 只登记（供心跳与"已跑多久"定位），永不拦截
        try {
            String sid = call.sessionId() == null ? "" : call.sessionId();
            inFlight.put(key(sid, call.callId()),
                    new Flight(System.currentTimeMillis(), call.name(), sid,
                            call.callId() == null ? "" : call.callId()));
        } catch (Throwable ignore) {
            /* 登记失败不影响工具执行 */
        }
        return Optional.empty();
    }

    @Override
    public ToolOutput after(Call call, long execMs, JsonNode args, Path workDir,
                            ToolOutput out, Throwable error) {
        String sid = call.sessionId() == null ? "" : call.sessionId();
        Flight f = inFlight.remove(key(sid, call.callId()));
        if (execMs < 0) return out;   // 被 before 拦截：没真执行，不记账
        long endedAt = System.currentTimeMillis();
        long startedAt = f != null ? f.startedAt : endedAt - execMs;
        String parent = subParent.get(sid);            // 顶层调用为 null
        String bucket = parent != null ? parent : sid; // 归并目标（父会话的 run）
        boolean interrupted = isInterrupted(out);
        RunAgg agg = runs.get(bucket);
        try {
            if (agg != null) agg.onTool(execMs, startedAt, endedAt, call.name(), interrupted, parent != null);
            // callId 必带：ToolState 落成 Completed 后 startedAt 就被替换掉了（只剩 completedAt），
            // 历史回放的"这条命令跑了多久"只能从计时事件按 callId 回查，没有第二个来源。
            String json = "{\"tool\":" + q(call.name()) + ",\"callId\":" + q(call.callId())
                    + ",\"ms\":" + execMs
                    + ",\"ok\":" + (out != null && !out.isError())
                    + ",\"interrupted\":" + interrupted
                    + ",\"startedAt\":" + startedAt + ",\"endedAt\":" + endedAt
                    + (agg == null ? "" : ",\"turn\":" + agg.turns)
                    + (parent == null ? "" : ",\"sub\":" + q(sid)) + "}";
            // 落库**归并到父会话**（用户选定的口径）：父会话的 summary 才看得见"子智能体里哪条命令最慢"。
            // 子会话本身没人翻历史，故不双写；"sub" 字段保留来源可追溯。
            store.appendEvent(bucket, EV_TOOL, json);
            bus.publish(new Events.ToolTiming(bucket, parent == null ? null : sid,
                    call.callId(), call.name(), execMs, out != null && !out.isError(), interrupted));
        } catch (Throwable bad) {
            log.debug("工具计时落库失败 tool=" + call.name() + "：" + bad);
        }
        return out;
    }

    // ---- 事件订阅 ----

    private void onEvent(EventBus.Event e) {
        if (e instanceof Events.RunStarted r) {
            String sid = nz(r.sessionId());
            if (isSub(sid)) return;              // 子智能体自己的 run：由父的 task 区间覆盖
            runs.put(sid, new RunAgg(System.currentTimeMillis()));
        } else if (e instanceof Events.TurnStarted t) {
            RunAgg a = runs.get(nz(t.sessionId()));
            if (a != null) a.turns = Math.max(a.turns, t.turn());
        } else if (e instanceof Events.SubagentStarted b) {
            if (b.subSessionId() != null && b.parentSessionId() != null) {
                subParent.put(b.subSessionId(), b.parentSessionId());
            }
        } else if (e instanceof Events.PermissionAsked p) {
            openClose(nz(p.sessionId()), nz(p.requestId()), p.askedAt(), true);
        } else if (e instanceof Events.PermissionResolved p) {
            openClose(nz(p.sessionId()), nz(p.requestId()), 0, false);
        } else if (e instanceof Events.QuestionAsked q) {
            openClose(nz(q.sessionId()), nz(q.requestId()), q.askedAt(), true);
        } else if (e instanceof Events.QuestionReplied q) {
            openClose(nz(q.sessionId()), nz(q.requestId()), 0, false);
        } else if (e instanceof Events.RunDone d) {
            finish(nz(d.sessionId()));
        }
    }

    /** 人工挂起的开/闭。子会话的挂起归并到父会话的桶（且计入重叠扣除）。 */
    private void openClose(String sessionId, String requestId, long at, boolean open) {
        if (requestId.isEmpty()) return;
        String sid = sessionId.isEmpty() ? sessionFromKey(requestId) : sessionId;
        String bucket = subParent.getOrDefault(sid, sid);
        RunAgg a = runs.get(bucket);
        if (a == null) return;
        if (open) a.openWait(requestId, at > 0 ? at : System.currentTimeMillis());
        else a.closeWait(requestId);
    }

    /**
     * run 收尾：算分解、落库、推事件，并摘除该会话的一切现场（不留跨 run 状态）。
     */
    private void finish(String sid) {
        if (isSub(sid)) return;   // 子智能体的 RunDone 不得截断父 run 的计时
        RunAgg a = runs.remove(sid);
        if (a == null) return;
        long now = System.currentTimeMillis();
        long total = Math.max(0, now - a.startedAt);
        long wait = a.waitMs(now);
        long tool = a.toolMs(now);            // 已扣除与挂起的交集
        long model = Math.max(0, total - tool - wait);
        // 清掉本 run 派生的子会话映射；残留会让下个 run 把无关会话归到已结束的桶上
        subParent.values().removeIf(sid::equals);
        try {
            String json = "{\"totalMs\":" + total + ",\"modelMs\":" + model + ",\"toolMs\":" + tool
                    + ",\"waitMs\":" + wait + ",\"turns\":" + a.turns + ",\"tools\":" + a.tools
                    + ",\"interrupted\":" + a.interrupted + ",\"slowest\":" + q(a.slowestName)
                    + ",\"slowestMs\":" + a.slowestMs + ",\"startedAt\":" + a.startedAt
                    + ",\"endedAt\":" + now + "}";
            store.appendEvent(sid, EV_RUN, json);
            bus.publish(new Events.RunTiming(sid, total, model, tool, wait, a.turns, a.tools,
                    a.interrupted, a.slowestName, a.slowestMs));
        } catch (Throwable bad) {
            log.debug("run 计时落库失败 sid=" + sid + "：" + bad);
        }
    }

    // ---- 心跳 ----

    private void tickSafely() {
        try {
            tick();
        } catch (Throwable bad) {
            log.debug("计时心跳异常（下秒继续）：" + bad);
        }
    }

    void tick() {
        if (inFlight.isEmpty()) return;
        long now = System.currentTimeMillis();
        for (Iterator<Map.Entry<String, Flight>> it = inFlight.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, Flight> en = it.next();
            Flight f = en.getValue();
            long elapsed = now - f.startedAt;
            // 兜底回收：after 从未回调（工具线程被硬杀），别让它常驻
            if (elapsed > DEF_INFLIGHT_TTL_MS) {
                it.remove();
                continue;
            }
            if (elapsed < tickAfterMs) continue;
            String parent = subParent.get(f.sessionId);
            String bucket = parent != null ? parent : f.sessionId;
            try {
                bus.publish(new Events.ToolTick(bucket, parent == null ? null : f.sessionId,
                        f.callId, f.name, elapsed));
            } catch (Throwable bad) {
                log.debug("心跳推送失败（下秒重试）：" + bad);
            }
        }
    }

    @Override
    public void close() {
        ticker.shutdownNow();
    }

    /**
     * 封存所有<b>未走完</b>的计时现场并落库 —— 进程 stop / 一轮结束时调用。
     *
     * <p><b>为什么需要它</b>：{@code run_timing} 只在 {@link Events.RunDone} 时写。被 SIGTERM 打断、
     * 或 {@code Error} 逃逸到 {@code run()} 之外而没发 RunDone 的那些 run，其耗时分解就<b>永远
     * 不存在</b> —— 事后看库里那次 30 分钟的运行是一条记录都没有的，恰是最该留证据的一次。
     * 本方法把这些 run 以 {@code sealedBy} 标记补一条 {@code run_timing}（口径与 finish 完全一致，
     * 只是多两个字段说明"这是收尾补的、不是自然结束"）。
     *
     * <p>在飞的工具不补 {@code tool_timing}：它们没有 {@code execMs}（真实执行区间只有
     * {@code after} 切面给得出），编出来的数字会被页面当成实测值消费，比没数更坏。
     * 但会把它们的 {@code sessionId|callId + 已跑时长} 打进本条 payload 的 {@code inFlight} 字段，
     * 排障时"停在哪条命令上"这个信息不能丢。
     *
     * <p>注意与只读的 {@link #inFlightJson(String)} 区分：那个是给 {@code /api/timing} 看的现场视图
     * （不改状态），封存用的 {@link #drainInFlightJson(String)} 会顺带摘除条目。
     *
     * <p>幂等：{@link #runs} 里的条目摘掉后才落库，重复调用第二次就是 0 条。
     *
     * @param onlySession 非空时只封存该会话（一轮 run 结束用）；null = 全部（进程退出用）
     * @param why         封存原因（{@code process-exit} / {@code run-end}），进 payload 的 {@code sealedBy}
     * @param limit       最多封存几条（防异常残留把退出预算全吃在序列化上）；{@code <=0} 取
     *                    {@link #DEF_SEAL_MAX}
     * @return 实际落库的条数
     */
    public int sealUnfinished(String onlySession, String why, int limit) {
        int max = limit > 0 ? limit : DEF_SEAL_MAX;
        int sealed = 0;
        for (Iterator<Map.Entry<String, RunAgg>> it = runs.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, RunAgg> en = it.next();
            if (onlySession != null && !onlySession.equals(en.getKey())) continue;
            if (sealed >= max) {
                // 不刷屏：一次退出只出声一条，剩余条数一并给出（同源噪声一次性化，CR-7）。
                log.warn("计时封存触顶 max={}，剩余 {} 个 run 现场未落库 why={}",
                        max, runs.size(), why);
                break;
            }
            String sid = en.getKey();
            RunAgg a = en.getValue();
            it.remove();   // 先摘再写：写失败也不留下"下次还能封"的错觉，预算比一条数值钱
            long now = System.currentTimeMillis();
            long total = Math.max(0, now - a.startedAt);
            long wait = a.waitMs(now);
            long tool = a.toolMs(now);
            try {
                String json = "{\"totalMs\":" + total + ",\"modelMs\":" + Math.max(0, total - tool - wait)
                        + ",\"toolMs\":" + tool + ",\"waitMs\":" + wait + ",\"turns\":" + a.turns
                        + ",\"tools\":" + a.tools + ",\"interrupted\":" + a.interrupted
                        + ",\"slowest\":" + q(a.slowestName) + ",\"slowestMs\":" + a.slowestMs
                        + ",\"startedAt\":" + a.startedAt + ",\"endedAt\":" + now
                        + ",\"sealedBy\":" + q(why) + ",\"inFlight\":" + drainInFlightJson(sid) + "}";
                store.appendEvent(sid, EV_RUN, json);
                sealed++;
            } catch (Throwable bad) {
                log.debug("计时封存落库失败 sid=" + sid + " why=" + why + "：" + bad);
            }
        }
        // 现场封完后子会话映射也该清掉：留着会让"下一个 run"把无关会话归到已结束的桶上。
        // 这里只清"父已不在 runs 表里"的条目，正常 run 期间的映射不动。
        subParent.values().removeIf(parent -> !runs.containsKey(parent));
        if (sealed > 0) log.info("计时现场封存 why={} 条数={} 预算内剩余现场={}", why, sealed, runs.size());
        return sealed;
    }

    /**
     * 封存前把在途工具名单带进 payload，且<b>清空</b>该会话的在飞登记。
     *
     * <p>清空是有意的：run 已经收尾，这些工具不会再有 {@code after} 回调，留在表里只会让
     * {@link #tick()} 每秒给一个不存在的会话推心跳（页面表现为"停服后又冒出一条 in-flight"）。
     * TTL 兜底要 30 分钟才生效，等不起。
     */
    private String drainInFlightJson(String sid) {
        String prefix = sid + "|";
        StringBuilder sb = new StringBuilder("[");
        boolean[] first = {true};
        inFlight.entrySet().removeIf(en -> {
            if (!en.getKey().startsWith(prefix)) return false;
            if (!first[0]) sb.append(',');
            first[0] = false;
            Flight f = en.getValue();
            sb.append("{\"tool\":").append(q(f.name))
                    .append(",\"callId\":").append(q(f.callId))
                    .append(",\"elapsedMs\":").append(Math.max(0, System.currentTimeMillis() - f.startedAt))
                    .append('}');
            return true;
        });
        return sb.append(']').toString();
    }

    /**
     * 正在跑的这一轮的<b>现场</b>读数（无进行中 run 时返回 {@code null}）。
     *
     * <p>这是刷新页面后唯一能接上"这句话已经等了多久"的服务端真值：事件的 {@code RunStarted}
     * 时刻若不落库，前端就只能从历史里最后一条 USER 消息的 {@code createdAt} 猜，而那条消息的
     * 落库时刻与 run 起点之间还夹着权限检查、历史重建等开销。
     *
     * <p>{@code toolMs}/{@code waitMs} 与收尾口径一致（已扣重叠），所以运行中看到的三个数
     * 与 run 结束后 chip 上的数是可以对上的，不会跳变。
     */
    public String currentRunJson(String sessionId) {
        RunAgg a = sessionId == null ? null : runs.get(sessionId);
        if (a == null) return "null";
        long now = System.currentTimeMillis();
        long total = Math.max(0, now - a.startedAt);
        long wait = a.waitMs(now);
        long tool = a.toolMs(now);
        return "{\"totalMs\":" + total + ",\"toolMs\":" + tool + ",\"waitMs\":" + wait
                + ",\"modelMs\":" + Math.max(0, total - tool - wait)
                + ",\"turns\":" + a.turns + ",\"tools\":" + a.tools
                + ",\"interrupted\":" + a.interrupted
                + ",\"startedAt\":" + a.startedAt
                + ",\"slowestMs\":" + a.slowestMs + ",\"slowestTool\":" + q(a.slowestName) + "}";
    }

    /**
     * 某会话当前仍在飞的动作（JSON 数组，供 /api/timing 的 {@code live} 字段）。
     *
     * <p>带 callId 是必须的：页面要靠它把读数<b>定位到具体那张工具卡</b>，只有工具名时同一轮里
     * 三个并发 bash 就无法区分是谁跑到了 47 秒 —— 而那正是"要不要点停止"要回答的问题。
     *
     * <p>必须按会话过滤：{@code inFlight} 是进程级表，serve 同时挂着多个会话，不过滤就会把
     * 别人的工具串进这个页面的读数里。归并桶的算法与 {@link #after} 保持一致（子会话归父会话），
     * 否则子智能体的在飞调用会在父页面上消失 —— 而那正是"父页面看着像卡死"的真身。
     */
    public String inFlightJson(String bucket) {
        long now = System.currentTimeMillis();
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        for (Flight f : inFlight.values()) {
            String parent = subParent.get(f.sessionId);
            String host = parent != null ? parent : f.sessionId;
            if (bucket != null && !bucket.equals(host)) continue;
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"tool\":").append(q(f.name))
                    .append(",\"callId\":").append(q(f.callId))
                    .append(",\"ms\":").append(Math.max(0, now - f.startedAt))
                    .append(",\"sub\":").append(parent == null ? "null" : q(f.sessionId))
                    .append('}');
        }
        return sb.append(']').toString();
    }

    // ---- 只读聚合（/api/timing）----

    /**
     * 会话累计计时：跨 run 的总耗时/分解、按工具分布、最慢调用。
     *
     * @param limit 各类事件最多读多少条；{@code <=0} 取 {@link StoreDefaults#DEF_EVENT_SCAN_MAX}
     * @return JSON 文本；无计时记录时各量为 0（前端显示"暂无计时数据"而不是报错）
     */
    public String summary(String sessionId, int limit) {
        int n = limit <= 0 ? StoreDefaults.DEF_EVENT_SCAN_MAX : Math.min(limit, StoreDefaults.DEF_EVENT_SCAN_MAX);
        List<String> runRows = store.recentEventPayloads(sessionId, EV_RUN, n);
        List<String> toolRows = store.recentEventPayloads(sessionId, EV_TOOL, n);
        long total = 0, tool = 0, wait = 0, model = 0;
        int turns = 0, toolCalls = 0, interrupted = 0;
        for (String p : runRows) {
            total += num(p, "totalMs");
            tool += num(p, "toolMs");
            wait += num(p, "waitMs");
            model += num(p, "modelMs");
            turns += (int) num(p, "turns");
            toolCalls += (int) num(p, "tools");
            interrupted += (int) num(p, "interrupted");
        }
        // 按工具名分布 + 最慢一次：页面要一眼看出"这轮卡在哪个环节"，光有总数没用。
        Map<String, long[]> byName = new LinkedHashMap<>();
        String slowestName = "";
        long slowestMs = 0;
        String slowestSub = null;
        for (String p : toolRows) {
            String name = text(p, "tool");
            long ms = num(p, "ms");
            long[] c = byName.computeIfAbsent(name == null ? "?" : name, k -> new long[2]);
            c[0]++;
            c[1] += ms;
            if (ms > slowestMs) {
                slowestMs = ms;
                slowestName = name;
                slowestSub = text(p, "sub");
            }
        }
        // 逐轮明细（升序，取最近若干条）：页面给每一轮的头部标"这轮跑了 1m42s"，
        // 靠的就是这个 —— 用户回头翻历史时要能看出哪一轮异常慢（死循环的那一轮往往高一个量级）。
        StringBuilder rd = new StringBuilder("[");
        for (int k = Math.max(0, runRows.size() - DEF_RUN_DETAIL_MAX); k < runRows.size(); k++) {
            if (k > Math.max(0, runRows.size() - DEF_RUN_DETAIL_MAX)) rd.append(',');
            String p = runRows.get(k);
            rd.append("{\"startedAt\":").append(num(p, "startedAt"))
                    .append(",\"endedAt\":").append(num(p, "endedAt"))
                    .append(",\"totalMs\":").append(num(p, "totalMs"))
                    .append(",\"modelMs\":").append(num(p, "modelMs"))
                    .append(",\"toolMs\":").append(num(p, "toolMs"))
                    .append(",\"waitMs\":").append(num(p, "waitMs"))
                    .append(",\"turns\":").append(num(p, "turns"))
                    .append(",\"tools\":").append(num(p, "tools"))
                    .append(",\"interrupted\":").append(num(p, "interrupted"))
                    .append(",\"slowestMs\":").append(num(p, "slowestMs"))
                    .append(",\"slowest\":").append(q(text(p, "slowest")))
                    .append('}');
        }
        rd.append(']');
        // 逐调用明细（callId → ms）：历史工具卡的耗时回查表，见 DEF_DETAIL_MAX 的说明。
        StringBuilder td = new StringBuilder("[");
        for (int k = Math.max(0, toolRows.size() - DEF_DETAIL_MAX); k < toolRows.size(); k++) {
            if (k > Math.max(0, toolRows.size() - DEF_DETAIL_MAX)) td.append(',');
            String p = toolRows.get(k);
            td.append("{\"callId\":").append(q(text(p, "callId")))
                    .append(",\"tool\":").append(q(text(p, "tool")))
                    .append(",\"ms\":").append(num(p, "ms"))
                    .append(",\"endedAt\":").append(num(p, "endedAt"))
                    .append(",\"sub\":").append(text(p, "sub") == null ? "null" : q(text(p, "sub")))
                    .append('}');
        }
        td.append(']');
        StringBuilder sb = new StringBuilder("{\"runs\":").append(runRows.size())
                .append(",\"totalMs\":").append(total)
                .append(",\"modelMs\":").append(model)
                .append(",\"toolMs\":").append(tool)
                .append(",\"waitMs\":").append(wait)
                .append(",\"turns\":").append(turns)
                .append(",\"toolCalls\":").append(toolCalls)
                .append(",\"interrupted\":").append(interrupted)
                .append(",\"slowestMs\":").append(slowestMs)
                .append(",\"slowestTool\":").append(q(slowestName))
                .append(",\"slowestSub\":").append(slowestSub == null ? "null" : q(slowestSub))
                // 现场读数（currentRun/live）由 /api/timing 顶层给，这里只出历史聚合，不重复算
                .append(",\"byTool\":[");
        int i = 0;
        for (Map.Entry<String, long[]> en : byName.entrySet()) {
            if (i++ > 0) sb.append(',');
            sb.append("{\"tool\":").append(q(en.getKey()))
                    .append(",\"count\":").append(en.getValue()[0])
                    .append(",\"ms\":").append(en.getValue()[1]).append('}');
        }
        sb.append("],\"runDetail\":").append(rd)
                .append(",\"toolDetail\":").append(td).append('}');
        return sb.toString();
    }

    // ---- 小工具 ----

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    /** 只作兜底：SubagentStarted 乱序/丢失时仍能把子归到一个桶，而不是把数据丢掉。 */
    private boolean isSub(String sid) {
        return subParent.containsKey(sid) || sid.startsWith(EngineDefaults.DEF_SUB_SESSION_PREFIX);
    }

    private static String key(String sessionId, String callId) {
        return sessionId + "|" + (callId == null ? "" : callId);
    }

    /** 事件没带 sessionId 的旧构造：从在飞记录里反查该调用属于哪个会话。 */
    private String sessionFromKey(String requestId) {
        String cid = callIdOf(requestId);
        for (Flight f : inFlight.values()) if (f.callId.equals(cid)) return f.sessionId;
        return "";
    }

    /**
     * requestId → callId。三种成型格式都来自引擎/工具层，跟着它们走才不会把人工等待挂错调用：
     * 审批是 {@code callId + ":" + tool}，doom 拦停是 {@code callId + "-doom"}，提问直接用 callId。
     */
    private static String callIdOf(String requestId) {
        int c = requestId.indexOf(':');
        if (c > 0) return requestId.substring(0, c);
        if (requestId.endsWith("-doom")) return requestId.substring(0, requestId.length() - 5);
        return requestId;
    }

    /** bash 被"停止"打断的判定（见 {@code ToolPrompts.BASH_ABORTED} 的 ERR_ABORTED 标记）。 */
    private static boolean isInterrupted(ToolOutput out) {
        return out != null && out.isError() && out.output() != null && out.output().contains("ERR_ABORTED");
    }

    private static long num(String json, String field) {
        try {
            JsonNode n = M.readTree(json).get(field);
            return n == null ? 0 : n.asLong();
        } catch (Exception bad) {
            return 0;
        }
    }

    private static String text(String json, String field) {
        try {
            JsonNode n = M.readTree(json).get(field);
            return n == null || n.isNull() ? null : n.asText();
        } catch (Exception bad) {
            return null;
        }
    }

    private static String q(String s) {
        if (s == null) return "null";
        StringBuilder sb = new StringBuilder(s.length() + 8).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.append('"').toString();
    }

    /** 一次在飞调用的现场（只读快照，故无需可变字段）。 */
    private static final class Flight {
        final long startedAt;
        final String name;
        final String sessionId;
        final String callId;

        Flight(long startedAt, String name, String sessionId, String callId) {
            this.startedAt = startedAt;
            this.name = name;
            this.sessionId = sessionId;
            this.callId = callId;
        }
    }

    /**
     * 一个 run 的现场。
     *
     * <p>同步策略：写入来自多个工具线程（并发批）与总线线程，读只在 run 收尾发生一次 ——
     * 用方法级 synchronized 兜住即可，不需要更细的锁（一次 run 的写入量是"几十到几百次"量级）。
     */
    static final class RunAgg {
        final long startedAt;
        volatile int turns;
        int tools;
        int interrupted;
        String slowestName = "";
        long slowestMs;
        /** 计入求和的工具区间（仅顶层调用）：[start, end, ms]。 */
        private final List<long[]> toolIv = new ArrayList<>();
        /** 已闭合的人工挂起区间 [start, end]。 */
        private final List<long[]> waitIv = new ArrayList<>();
        /** 仍挂着的人工等待：requestId → 起始时刻。 */
        private final Map<String, Long> openWaits = new LinkedHashMap<>();
        private long toolRaw;

        RunAgg(long startedAt) {
            this.startedAt = startedAt;
        }

        synchronized void onTool(long ms, long startedAt, long endedAt, String name,
                                 boolean interrupted, boolean nested) {
            tools++;
            if (interrupted) this.interrupted++;
            if (!nested) {
                if (toolIv.size() >= MAX_INTERVALS) toolIv.remove(0);
                toolIv.add(new long[]{startedAt, endedAt, ms});
                toolRaw += ms;
            }
            // 最慢一次要跨子智能体看：用户要的是"哪条命令最慢"，不是"哪条顶层调用最慢"
            if (ms > slowestMs) {
                slowestMs = ms;
                slowestName = name;
            }
        }

        synchronized void openWait(String requestId, long at) {
            if (openWaits.size() >= MAX_WAITS) openWaits.keySet().stream().findFirst().ifPresent(openWaits::remove);
            openWaits.put(requestId, at);
        }

        synchronized void closeWait(String requestId) {
            Long at = openWaits.remove(requestId);
            if (at == null) return;
            long now = System.currentTimeMillis();
            if (waitIv.size() >= MAX_WAITS) waitIv.remove(0);
            waitIv.add(new long[]{Math.min(at, now), now});
        }

        /** 人工挂起总时长（并集）。仍未关闭的挂起算到 {@code now}。 */
        synchronized long waitMs(long now) {
            List<long[]> all = new ArrayList<>(waitIv.size() + openWaits.size());
            all.addAll(waitIv);
            for (long at : openWaits.values()) all.add(new long[]{Math.min(at, now), now});
            return union(all);
        }

        /**
         * 工具耗时 = 各区间<b>扣除与人工挂起重叠</b>后的和（见类注释「两处必须扣掉的重叠」）。
         *
         * <p>无挂起记录时直接返回原值 —— 绝大多数 run 走这条快路（也避免 union 排序的开销）。
         */
        synchronized long toolMs(long now) {
            List<long[]> waits = new ArrayList<>(waitIv.size() + openWaits.size());
            waits.addAll(waitIv);
            for (long at : openWaits.values()) waits.add(new long[]{Math.min(at, now), now});
            if (waits.isEmpty()) return toolRaw;
            long sum = 0;
            for (long[] t : toolIv) {
                long free = t[2];
                for (long[] w : waits) {
                    long ov = Math.min(t[1], w[1]) - Math.max(t[0], w[0]);
                    if (ov > 0) free -= ov;
                }
                sum += Math.max(0, free);
            }
            return sum;
        }

        /** 区间并集总长（按起点排序后线性合并）。 */
        static long union(List<long[]> iv) {
            if (iv.isEmpty()) return 0;
            iv.sort((x, y) -> Long.compare(x[0], y[0]));
            long sum = 0;
            long cs = iv.get(0)[0], ce = iv.get(0)[1];
            for (int i = 1; i < iv.size(); i++) {
                long[] c = iv.get(i);
                if (c[0] > ce) {
                    sum += Math.max(0, ce - cs);
                    cs = c[0];
                    ce = c[1];
                } else if (c[1] > ce) {
                    ce = c[1];
                }
            }
            return sum + Math.max(0, ce - cs);
        }
    }
}
