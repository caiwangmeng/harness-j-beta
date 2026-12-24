package dev.harnessj.engine;

import dev.harnessj.context.DoomTracker;

/**
 * 单次 run 的可变状态（执行前 doom_loop 计数 + 审批拒绝标志）。
 * 必须是 per-run 而非实例字段：serve 全局共用一个引擎，一旦 blocked 跨 run 残留，
 * 之后每个会话的每轮都会在第一次工具调用后立刻 break（表现为「模型说要核查，然后没下文」）。
 *
 * <p>本类从 {@code AgentEngine} 搬出为独立文件（2026-12-22 拆分第一步），**内容逐字节未改**，
 * 仅可见性由 {@code private static final} 放宽为 package-private —— 跨文件必须如此，
 * 不代表它可被 engine 包外的任何地方使用（它是主循环私有协议，字段语义与 loop/streamOnce
 * 的控制流耦合，外用即破坏 per-run 隔离这条不变式）。
 *
 * <p><b>禁止在本类放 per-session 缓存</b>（拆分评估 §D1③）：本类的生命周期是 run，
 * 而 ratio / 窗口回落这类缓存的生命周期是会话且真源在 store。两者混装会让下一次改动
 * 顺手把本类挂成引擎字段，直接复现上面那条 blocked 残留事故。缓存归 WindowGauge（待建）。
 */
final class RunState {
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

    /**
     * 本 run 内<b>最近一步</b>（{@code streamOnce}）的正文长度与尾部快照，由 {@code streamOnce} 写。
     *
     * <p>为什么必须在这里记，而不是在决策点读消息对象：{@code Phase1/Phase2 共用同一条 assistant}
     * （{@code AgentEngine} 的 {@code boolean hadCalls = false;} 之前那条占位由 :430  appendMessage
     * 产生），而每步收尾走的是 {@code assistant.withParts(...)} —— {@code Message.withParts}
     * 是<b>整段替换</b>，Phase2 不产文本时 Phase1 写进去的计划句被静默抹掉。实测印证（全库
     * assistant parts 形态统计）：{@code (reasoning, 无text, tool)} 652 条 vs
     * {@code (reasoning, text, tool)} 428 条 —— 前者就是计划句被覆盖的现场。
     * 所以在决策点读 {@code assistant.text()} 恒为空，只能由步内自记。
     *
     * <p>{@code lastStepTail} 只留尾部 64 字符（够判「…吗？」「要我…还是…」这类征询句），
     * 不留整段正文：本类生命周期是 run，但 serve 同 JVM 多会话并发，全量正文驻留会顶穿
     * {@code -XX:SoftMaxHeapSize=384m} 并把 G1 周期回收打回 full GC —— 这是有先例的。
     */
    int lastStepTextChars = -1;
    volatile String lastStepTail;
    /**
     * 本 run 内最近一步的 output tokens（usage 缺失记 0）。
     *
     * <p><b>只挡得住脚本耗尽兜底，挡不住正常结束的脚本</b> —— 这是 V1/V2 实验打出来的，
     * 别再当成 mock 隔离手段：{@code MockLlmClient} 耗尽时发 {@code Finish(STOP, Usage.ZERO)}
     * 确实 output==0，但测试脚本<b>自己写的最后一步</b>是 {@code Usage(6,1,…)}（output=1），
     * 与真实提前交卷同貌，V2 实测照样打穿 {@code EventSequenceGoldenTest} 等 3 处。
     * ⇒ mock 隔离只能靠 {@code EngineConfig.prematureStopNudge} 开关，见 watcher。
     *
     * <p>剩下的实际用途：真实请求里「provider 一个 token 没吐就被掐流」也落在 output==0，
     * 那属于中断兜底（空壳/孤儿注入）的职责，这里顺手排除。
     */
    int lastStepOutput;
    /**
     * 本 run 内最近一步 provider 回传的收口<b>原值</b>（null = 该 provider 没发 Finish 事件）。
     *
     * <p><b>只作留痕维度，不作判据</b>：{@code MockLlmClient} 耗尽时显式发
     * {@code Finish(FINISH_STOP, Usage.ZERO)}，与网关真回 {@code end_turn} <b>同值为 "stop"</b>，
     * 这个维度上真假交卷根本不可分。
     *
     * <p>留着它是为了量另一件事：{@code AgentEngine} 收口分层的最后一支是「provider 没发
     * Finish → 引擎兜底成 stop」，这条分支在真实网关上多久走一次此前完全看不见；
     * 本字段非 null 即说明走的是 provider 明示，为 null 则是引擎代答。
     */
    volatile String lastProviderFinish;
    /**
     * 本 run 内「提前交卷」形状已命中的次数。
     *
     * <p>必须有：观测点在 {@code !hadCalls} 分支，而运行中转向（steering）会让同一 run
     * 多次走到这里 —— 每次都打 WARN 就把日志刷没了（同 {@code doomBypassed} 的教训：
     * 一条不发又回到"防护静默空转没人知道"）。故首条打 WARN，之后只累加计数并继续写事件。
     */
    int prematureDetections;
    /** 本 run 内「Phase2 确实吐出过工具」的步数。>0 是「提前交卷」判据的必要前提。 */
    int toolSteps;

    int turn;                         // 仅观测用：事件/日志带轮次
}
