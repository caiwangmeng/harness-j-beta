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
    int turn;                         // 仅观测用：事件/日志带轮次
}
