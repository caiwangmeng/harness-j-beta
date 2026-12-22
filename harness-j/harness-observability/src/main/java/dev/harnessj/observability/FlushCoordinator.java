package dev.harnessj.observability;

import dev.harnessj.common.FlushDefaults;
import dev.harnessj.common.FlushScope;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;

/**
 * 落库收尾编排器 —— 进程 stop / 一轮结束时"把所有数据落库"的唯一出口。
 *
 * <p><b>为什么放在 observability 而不是 cli</b>（CR-11.2）：本类只做<b>机制</b>——按注册序执行步骤、
 * 卡总预算、逐步隔离异常、幂等防重入、把结果汇成一份可读报告。它不含任何"落什么"的业务知识，
 * 因此可被任意入口（serve 常驻、CLI 单次 run、bench 多进程）复用。真正的落库动作由各层
 * 以 {@link Step} 注册进来（在途 run 收敛、计时现场封存、运行日志刷盘/归档、store checkpoint）。
 *
 * <h2>四条硬约束</h2>
 * <ol>
 *   <li><b>不阻塞退出</b>：整轮有总预算（{@link FlushDefaults#DEF_EXIT_BUDGET_MS}），每步再拿
 *       剩余时间当 deadline。超预算的后续步骤标 {@code skipped-budget} 直接跳过 ——
 *       收尾超过 {@code harness-j-stop.sh} 的 SIGTERM 窗口就是被 {@code kill -9}，那比少做几步更糟
 *       （库会留半截 WAL）。约束由 {@code ConstantGuards} 的 C-CONST-G 在启动期钉住。</li>
 *   <li><b>幂等</b>：{@link FlushScope#PROCESS_EXIT} 只跑成一次。同一次退出里 {@code app.onClose()}、
 *       {@code RunLog} 的兜底 hook、serve 的 {@code /api/shutdown} 都可能调它，第二次直接返回 false ——
 *       否则会写出两条 process_exit 事件、checkpoint 跑两遍。</li>
 *   <li><b>步骤互不影响</b>：任何一步抛 {@code Throwable} 都就地吞掉并记账，继续下一步。
 *       收尾链路上"一个环节挂了"不得连带丢掉其它环节的数据（CR-7 同源要求）。</li>
 *   <li><b>可观测</b>：报告经 {@code reporter} 交回装配层落库（event 表），并由调用方打日志。
 *       不这么做的话，"到底落全了没有"就只能靠翻库猜，正是要治的病。</li>
 * </ol>
 *
 * <h2>并发：为什么必须用锁而不是 CAS</h2>
 * 收尾步骤来自三类线程：run 线程（RUN_END）、HTTP 线程（{@code /api/shutdown}）、
 * JVM hook 线程（SIGTERM）。CAS 只挡得住"别做两遍"，挡不住"<b>别同时做</b>"——
 * 而这里的步骤彼此有严格次序（先封观测、再 checkpoint、最后关流），两条收尾线程交错执行
 * 会出现"checkpoint 排在事件写入之前"，等于白做。故用一把可重入锁串行化：
 * <ul>
 *   <li>RUN_END 抢不到锁就<b>直接放弃</b>（说明有人在收尾，它做的事会被那次收尾覆盖，
 *       而抢锁期间阻塞会把 run 线程挂住）；</li>
 *   <li>PROCESS_EXIT 最多等自己的预算（正常 RUN_END 只占几百毫秒，几乎总能拿到）。</li>
 * </ul>
 * 死锁风险：exit flush 会等在途 run 收尾（{@link RunLedger#settle}），而那个 run 结束时可能正好
 * 想跑 RUN_END —— 它抢不到锁直接返回，于是 exit flush 的等待不会自锁。这是选"放弃"而不是
 * "排队"的第二个理由。
 */
public final class FlushCoordinator {

    private static final dev.harnessj.log.Log log = dev.harnessj.log.Logs.get(FlushCoordinator.class);

    /**
     * 一步收尾动作。
     *
     * <p>{@code deadlineMs} 是<b>绝对</b>时刻（{@code System.currentTimeMillis()} 口径）：
     * 能等的步骤（等在途 run 收尾）应自己拿它做上限，而不是靠协调器中断线程 —— hook 线程上
     * 随便 interrupt 别人正在跑的写库操作，只会把落库动作本身打断。
     */
    public interface Step {

        // ---- 阶段（决定执行序；同阶段内按注册序）----
        // 为什么用显式阶段号而不是"谁先注册谁先跑"：装配点分散在 Assemble 与 ServeCommand
        // （IM 通道只有 serve 挂了才有），注册序会随挂载时机变化。而收尾的因果链是固定的：
        //   让在途 run 停下来 → 封观测现场 → 收旁路通道(IM) → <报告落 event 表> → 刷/关日志流 → WAL 回放进主库。
        // 两处顺序是硬要求，错了就白做：
        //   1) 报告必须早于 checkpoint —— 否则"我落库了"这条证据本身不在主库里，重启后读不到；
        //   2) checkpoint 必须最后 —— 前面任何一步都可能再写 event（封存计时、写报告），
        //      先 checkpoint 就等于把最新的几行留在 -wal 里等死。
        /** 关闸：断掉一切<b>会新起任务</b>的入口（IM 长连接、外部触发器）。必须早于 QUIESCE ——
         * 否则"等在途 run 结束"是个追不上的移动靶：新消息随时把下一轮点起来。 */
        int PHASE_GATE = 5;
        int PHASE_QUIESCE = 10;
        int PHASE_OBSERVE = 20;
        int PHASE_SIDECAR = 30;
        /** 刷日志流（不关）。必须排在报告之前，否则 event 里的"最后一行"读数会缺掉还没落盘的尾行。 */
        int PHASE_LOG_FLUSH = 40;
        /** {@link #reporter} 回调 + 汇总日志发生在此阶段（见 {@link #doFlush}）。 */
        int PHASE_REPORT = 50;
        int PHASE_STORE = 60;
        /**
         * 关日志后端与日志流 —— <b>永远最后</b>。
         *
         * <p>两个原因：① 前面每一步都会打日志，流一旦关掉，后续步骤的留痕就只进控制台
         * 不进会话文件（表现为"日志莫名断了"）；② log4j2 的 console appender 绑的就是
         * {@code RunLog} 的 tee 流，先关 tee 会让 backend 在关闭过程中往已关闭的流里写。
         */
        int PHASE_LOG_CLOSE = 70;

        /** 报告里的稳定标识（可 grep）。重名视为替换，不会重复执行。 */
        String name();

        /** 执行阶段，取上面的 {@code PHASE_*}。默认排在旁路收尾一档（IM/绑定这类）。 */
        default int phase() {
            return PHASE_SIDECAR;
        }

        /**
         * 本步骤是否适用于这一档收尾。默认两档都跑。
         *
         * <p>为什么是协调器的一等概念，而不是让每个注册点自己写 {@code if (scope != ...) return;}：
         * ① 漏判的后果是<b>不可逆动作被反复执行</b>——实测踩过"每轮 run 结束都摘一次 IM 长连接"
         * （{@code ImMount.stopped} 置位后不再重挂，于是服务答完第一句话，飞书侧就永久收不到消息），
         * 这种失效不抛异常，注释与 review 都拦不住；
         * ② 更隐蔽的是<b>报告会撒谎</b>：自己判空的步骤照样被记成 {@code done(0ms)}，
         * 读报告的人以为"IM 已摘除"，而它根本没跑。判空交给 {@code applies} 后，
         * 不适用的步骤<b>不进报告</b>，报告里出现的就是真做过的。
         */
        default boolean applies(FlushScope scope) {
            return true;
        }

        /**
         * @param scope      收尾作用域
         * @param deadlineMs 绝对截止时刻；已到点就应尽快返回，不要用抛异常表达"来不及"
         * @param session    {@link FlushScope#RUN_END} 时是刚结束的那个会话（步骤据此<b>只</b>收敛它，
         *                   别的会话还在跑）；{@link FlushScope#PROCESS_EXIT} 时为 null = 全量。
         *                   用参数而不是字段：字段要在 try/finally 里维护复位，且两个作用域并发时
         *                   后写者会污染前者的语义（锁只保证不交错执行，不保证 hint 不过期）。
         */
        void run(FlushScope scope, long deadlineMs, String session) throws Exception;
    }

    /** 一步的执行结果。status 取 {@link FlushDefaults#STEP_DONE}/{@code STEP_FAILED}/{@code STEP_SKIPPED_BUDGET}。 */
    public record Result(String name, String status, long ms, String error) {
    }

    /**
     * 一轮收尾的报告。
     *
     * @param pending 回调 {@code reporter} 那一刻<b>还没跑</b>的步骤名。
     *                报告是在 PHASE_REPORT 落库的（为了让"已落库"这条证据本身进主库），
     *                所以它天生不完整；不带这个字段就会让人以为收尾只做了这几步。
     *                收尾全跑完后 {@link #lastReport()} 里的 pending 是空表。
     */
    public record Report(FlushScope scope, long startedAt, long totalMs, List<Result> results,
                         List<String> pending) {

        public Report(FlushScope scope, long startedAt, long totalMs, List<Result> results) {
            this(scope, startedAt, totalMs, results, List.of());
        }

        /** 有没有步骤没做成（跳过或异常）——决定调用方打 INFO 还是 WARN。 */
        public boolean degraded() {
            for (Result r : results) if (!FlushDefaults.STEP_DONE.equals(r.status())) return true;
            return false;
        }

        /** 单行摘要 {@code name=status(3ms); ...}，日志与事件 payload 共用一份，避免两处口径漂移。 */
        public String describe() {
            StringBuilder sb = new StringBuilder();
            for (Result r : results) {
                if (sb.length() > 0) sb.append("; ");
                sb.append(r.name()).append('=').append(r.status()).append('(').append(r.ms()).append("ms)");
                if (r.error() != null) sb.append('[').append(r.error()).append(']');
            }
            if (pending != null && !pending.isEmpty()) sb.append(" pending=").append(pending);
            return sb.toString();
        }

        /**
         * 纯步骤视图（{@code name → {status, ms, error}}），供装配层直接塞进 JSON 的 steps 字段。
         *
         * <p>{@code pending} <b>不</b>混在这里面：它是"一轮收尾"的属性，不是某个步骤的状态。
         * 混进同一个 map 会让读库的人以为 pending 是一个跑失败的步骤名（而它偏偏是数组，
         * 与同层其它对象的形状都不一样）。
         */
        public Map<String, Object> stepsMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            for (Result r : results) {
                Map<String, Object> v = new LinkedHashMap<>();
                v.put("status", r.status());
                v.put("ms", r.ms());
                if (r.error() != null) v.put("error", r.error());
                m.put(r.name(), v);
            }
            return Collections.unmodifiableMap(m);
        }
    }

    private final List<Step> steps = new ArrayList<>();
    private final BiConsumer<FlushScope, Report> reporter;
    private final long exitBudgetMs;
    private final long runBudgetMs;
    private final ReentrantLock lock = new ReentrantLock();
    /** 退出收尾已被某线程<b>认领</b>（持锁并开始跑）。 */
    private final AtomicBoolean exitClaimed = new AtomicBoolean();
    /** 退出收尾<b>跑完</b>（含部分步骤失败）。第二个调用者据此判断"等不到锁也没关系"。 */
    private final AtomicBoolean exitDone = new AtomicBoolean();
    private volatile Report last;

    /**
     * @param reporter     报告落地回调（可为 null）。装配层用它把 process_exit 写进 event 表；
     *                     <b>回调自身的异常也被吞掉</b> —— 报告是最后一环，它挂了不能把已完成的事实抹掉。
     * @param exitBudgetMs 进程退出预算；{@code <=0} 回落 {@link FlushDefaults#DEF_EXIT_BUDGET_MS}
     * @param runBudgetMs  单轮收尾预算；{@code <=0} 回落 {@link FlushDefaults#DEF_RUN_BUDGET_MS}
     */
    public FlushCoordinator(BiConsumer<FlushScope, Report> reporter, long exitBudgetMs, long runBudgetMs) {
        this.reporter = reporter;
        this.exitBudgetMs = exitBudgetMs > 0 ? exitBudgetMs : FlushDefaults.DEF_EXIT_BUDGET_MS;
        this.runBudgetMs = runBudgetMs > 0 ? runBudgetMs : FlushDefaults.DEF_RUN_BUDGET_MS;
    }

    public FlushCoordinator() {
        this(null, 0, 0);
    }

    /**
     * 造一个<b>只在进程退出</b>执行的步骤（作用域由 {@link Step#applies} 兜住，注册点不可能漏判）。
     *
     * <p>收尾里有一类动作是<b>不可逆</b>的：摘 IM 长连接、关日志流、关库。这类必须走本工厂，
     * 不要手写 scope 判断——理由见 {@link Step#applies}（漏判不抛异常，还会让报告撒谎）。
     * 两档都要做的步骤（刷日志流、封计时现场）直接实现 {@link Step} 即可。
     */
    public static Step exitOnly(String name, int phase, ExitAction action) {
        return new Step() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public int phase() {
                return phase;
            }

            @Override
            public boolean applies(FlushScope scope) {
                return scope == FlushScope.PROCESS_EXIT;
            }

            @Override
            public void run(FlushScope scope, long deadlineMs, String session) throws Exception {
                action.run(deadlineMs, session);
            }
        };
    }

    /** {@link #exitOnly} 的动作体（已确保只在进程退出时被调）。 */
    public interface ExitAction {
        void run(long deadlineMs, String session) throws Exception;
    }

    /**
     * 注册一步。同名替换（重复装配不会让一个动作跑两遍）。
     * 执行序 = {@link Step#phase()} 升序，同阶段按注册序（{@link List#sort} 是稳定排序）。
     */
    public FlushCoordinator register(Step step) {
        if (step == null || step.name() == null || step.name().isBlank()) return this;
        synchronized (steps) {
            steps.removeIf(s -> s.name().equals(step.name()));
            steps.add(step);
            steps.sort(java.util.Comparator.comparingInt(Step::phase));
        }
        return this;
    }

    /** 已注册步骤名（按执行序）。装配自检与日志用。 */
    public List<String> stepNames() {
        synchronized (steps) {
            List<String> out = new ArrayList<>(steps.size());
            for (Step s : steps) out.add(s.name());
            return out;
        }
    }

    /** 进程退出是否已经收过尾（入口层据此决定"要不要把在途 run 再等一遍"）。 */
    public boolean exitFlushed() {
        return exitDone.get();
    }

    public Report lastReport() {
        return last;
    }

    /** 生效预算（自检与日志用，别把魔法数散到使用处）。 */
    public long budget(FlushScope scope) {
        return scope == FlushScope.PROCESS_EXIT ? exitBudgetMs : runBudgetMs;
    }

    /**
     * 跑一轮收尾。
     *
     * @return true=本轮真的执行了步骤；false=退出收尾已完成过（幂等跳过）、或没抢到锁、或无步骤。
     *         调用方据此判断"我该不该再等一次"。
     */
    public boolean flush(FlushScope scope) {
        return flush(scope, null);
    }

    /**
     * @param sessionHint 仅 {@link FlushScope#RUN_END} 有意义：只收敛这个会话的现场（别的会话还在跑，
     *                    它们的 run 现场必须留着）。传 null 表示"整进程视角"，进程退出走这条。
     */
    public boolean flush(FlushScope scope, String sessionHint) {
        boolean exit = scope == FlushScope.PROCESS_EXIT;
        if (exit && exitDone.get()) {
            log.debug("flush skip scope={} 已完成（幂等）budget={}ms", scope.tag, exitBudgetMs);
            return false;
        }
        Boolean locked = tryEnter(scope, exit);
        if (locked == null) return false;      // 抢锁失败但已有人负责（正常幂等）
        if (!locked) return false;
        try {
            // 拿到锁后<b>再判一次</b>：入口检查与 tryLock 之间有窗口，期间另一线程可能已经
            // 跑完（onClose 与 shutdown hook 实测就是在同一次退出里前后脚到达）。
            // 少这一道就会把整条收尾序列跑两遍：两条 process_exit 事件、两次 checkpoint。
            if (exit && exitDone.get()) {
                log.debug("flush skip scope={} 持锁者已完成（幂等）", scope.tag);
                return false;
            }
            if (exit) exitClaimed.set(true);
            boolean ran = doFlush(scope, sessionHint);
            if (exit) {
                if (ran) exitDone.set(true);
                // 没做成事（无步骤）就把认领位退回：否则"装配早期的一次空 flush"会永久占住
                // 退出幂等位，等步骤真注册上时已经再也跑不动了。
                else exitClaimed.set(false);
            }
            return ran;
        } finally {
            lock.unlock();
        }
    }


    /**
     * 拿锁。RUN_END 抢不到就放弃（见类注释「并发」），PROCESS_EXIT 最多等自己的预算。
     *
     * @return {@code TRUE}=已持锁可执行；{@code FALSE}=放弃本轮；{@code null}=放弃但<b>有人已负责</b>
     *         （调用方按幂等成功看待，不该报错）。用包装类型而不是 boolean 是为了把这两种
     *         "都没跑"区分开 —— 前者是真故障（另一次收尾卡死），后者是正常竞态。
     */
    private Boolean tryEnter(FlushScope scope, boolean exit) {
        if (!exit) {
            if (lock.tryLock()) return Boolean.TRUE;
            log.debug("flush skip scope={} 已有收尾在跑，本轮不抢锁", scope.tag);
            return Boolean.FALSE;
        }
        try {
            if (lock.tryLock(exitBudgetMs, TimeUnit.MILLISECONDS)) return Boolean.TRUE;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            log.error("flush 被中断 scope={}，收尾未完成", scope.tag);
            return Boolean.FALSE;
        }
        // 等满预算仍拿不到锁。三种可能，只最后一种是故障：
        //   a) 持锁者已跑完（我们在它释放锁前超时）→ 正常幂等，按"已负责"返回；
        //   b) 持锁者是<b>另一次退出收尾</b>（exitClaimed）且仍在预算内推进 → 同样按已负责处理；
        //   c) 锁被某个 RUN_END 或卡死的步骤占着 → 必须出声，否则"没做 checkpoint"无人知晓。
        if (exitDone.get()) {
            log.debug("flush skip scope={} 另一次收尾已完成（幂等）", scope.tag);
            return null;
        }
        if (exitClaimed.get()) {
            log.warn("flush skip scope={} 另一次退出收尾进行中（未超时），本轮不重复", scope.tag);
            return null;
        }
        log.error("flush 放弃 scope={}：{}ms 内未拿到收尾锁，锁被非退出收尾的长步骤占住；"
                + "真源已同步落库，最坏是本次未做 checkpoint 与未封计时现场", scope.tag, exitBudgetMs);
        return Boolean.FALSE;
    }

    private boolean doFlush(FlushScope scope, String session) {
        long t0 = System.currentTimeMillis();
        long deadline = t0 + budget(scope);
        List<Step> snapshot;
        synchronized (steps) {
            snapshot = List.copyOf(steps);
        }
        if (snapshot.isEmpty()) {
            log.debug("flush scope={} 无已注册步骤，直接返回", scope.tag);
            return false;
        }
        List<Result> results = new ArrayList<>(snapshot.size());
        boolean reported = false;
        // 不适用的步骤<b>不写进报告</b>（见 Step#applies 的"报告会撒谎"一条）。
        // 代价是报告条数在两档之间不同，这是刻意的：run-end 报告只有 2~3 步，
        // 正好说明"每轮只做这点事"，而退出报告该有 6 步 —— 少了就是被预算跳掉了。
        snapshot = snapshot.stream().filter(s -> applies(s, scope)).toList();
        if (snapshot.isEmpty()) {
            log.debug("flush scope={} 没有适用的步骤（注册了 {} 步）", scope.tag, steps.size());
            return false;
        }
        for (Step s : snapshot) {
            // 报告回调点：落在 PHASE_REPORT 之前跑完的那些步骤之后（见 Step 阶段注释）。
            // 这样 process_exit 事件行本身会先写进库里，随后的 checkpoint 才有东西可回放；
            // 反过来的话，"我已落库"这条证据就只能活在 -wal 里等下一次开库。
            if (!reported && s.phase() >= Step.PHASE_REPORT) {
                emitReport(scope, t0, results, snapshot);
                reported = true;
            }
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) {
                results.add(new Result(s.name(), FlushDefaults.STEP_SKIPPED_BUDGET, 0,
                        "预算用尽（budget=" + budget(scope) + "ms）"));
                continue;
            }
            long one = System.currentTimeMillis();
            try {
                s.run(scope, deadline, session);
                results.add(new Result(s.name(), FlushDefaults.STEP_DONE,
                        System.currentTimeMillis() - one, null));
            } catch (Throwable bad) {
                // 收尾步骤失败必须留痕（CR-7：不是静默、也不是上抛打断后续步骤）。
                // ERROR 级：走到这里说明数据真的没落下去。
                log.error(bad, "flush step 失败 scope={} step={} budget={}ms 剩余={}ms",
                        scope.tag, s.name(), budget(scope), deadline - System.currentTimeMillis());
                results.add(new Result(s.name(), FlushDefaults.STEP_FAILED,
                        System.currentTimeMillis() - one, brief(bad)));
            }
        }
        if (!reported) emitReport(scope, t0, results, snapshot);
        // 终态报告：入口层（/api/shutdown 的响应、onClose 的日志）要的是"全部步骤跑完"的结果，
        // 而不是 emitReport 那份缺了 checkpoint/关流的中间态。
        last = new Report(scope, t0, System.currentTimeMillis() - t0,
                Collections.unmodifiableList(new ArrayList<>(results)), List.of());
        // 这里<b>不再</b>打一条汇总日志：走到这一步 PHASE_LOG_CLOSE 多半已经把日志流关掉，
        // 那条 INFO 只会进控制台、不进会话文件，形成"屏幕上有、日志里没有"的错位。
        // 唯一进文件的汇总在 emitReport 里（含 pending 清单，明确声明哪些步骤还没跑）。
        return true;
    }

    /**
     * 把当前进度交给 {@code reporter} 并就地打汇总日志。
     *
     * <p>时机的两难与解法：报告要<b>落进库</b>才找得到（所以不能等日志关掉），但落库那一刻
     * 关流/checkpoint 还没跑，报告天生不完整。做法是带上 {@code pending} 字段如实声明
     * "下面这几步还没做"，并在这时（流还开着）打唯一的汇总日志。
     */
    private void emitReport(FlushScope scope, long t0, List<Result> done, List<Step> all) {
        List<String> pending = pendingSteps(done, all);
        Report rep = new Report(scope, t0, System.currentTimeMillis() - t0,
                Collections.unmodifiableList(new ArrayList<>(done)), pending);
        last = rep;
        if (rep.degraded()) {
            log.warn("flush scope={} total={}ms budget={}ms steps={} 有降级: {}",
                    scope.tag, rep.totalMs(), budget(scope), done.size(), rep.describe());
        } else {
            log.info("flush scope={} total={}ms budget={}ms steps={}",
                    scope.tag, rep.totalMs(), budget(scope), rep.describe());
        }
        if (reporter == null) return;
        try {
            reporter.accept(scope, rep);
        } catch (Throwable bad) {
            // 报告落库自身失败：只留痕，绝不上抛（前面各步已经做完了）。
            log.error(bad, "flush 报告落库失败 scope={} : {}", scope.tag, brief(bad));
        }
    }

    /** 步骤适用性判定，<b>判定本身出错按"适用"处理</b>：宁可多跑一步（步骤内部还有异常隔离），
     *  也不能因为一个自定义 applies 抛异常就让 checkpoint/关流这类必做动作静默消失。 */
    private static boolean applies(Step s, FlushScope scope) {
        try {
            return s.applies(scope);
        } catch (Throwable bad) {
            log.error(bad, "flush 步骤作用域判定异常，按适用处理 step={} scope={}", s.name(), scope.tag);
            return true;
        }
    }

    /** 尚未执行的 PHASE_REPORT 及之后的步骤名。 */
    private static List<String> pendingSteps(List<Result> done, List<Step> all) {
        List<String> pending = new ArrayList<>();
        for (Step s : all) {
            if (s.phase() < Step.PHASE_REPORT) continue;
            boolean ran = false;
            for (Result r : done) if (r.name().equals(s.name())) ran = true;
            if (!ran) pending.add(s.name());
        }
        return pending;
    }

    private static String brief(Throwable t) {
        String m = t.getMessage();
        String s = t.getClass().getSimpleName() + (m == null ? "" : ": " + m);
        return s.length() <= 200 ? s : s.substring(0, 200) + "…";
    }
}
