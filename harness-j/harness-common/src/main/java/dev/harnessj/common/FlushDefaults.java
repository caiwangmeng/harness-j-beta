package dev.harnessj.common;

/**
 * 落库收尾（flush）的默认值。
 *
 * <p>唯一必须与外部脚本对齐的是 {@link #DEF_EXIT_BUDGET_MS}：{@code bin/harness-j-stop.sh} 发出
 * SIGTERM 后只等 {@code 20 × 0.25s = 5s} 就升级到 SIGKILL。收尾预算若 ≥ 这个窗口，实测表现是
 * "stop 脚本判定服务无响应 → kill -9 → 正在跑的 run 一个字都没落库"，比没有 flush 更糟。
 * 故取 3s，留 2s 给 JVM 自身的关闭序列（hook 串行、其他 appender 收尾）。
 *
 * <p>改这个值必须同步改 stop 脚本的等待轮数，否则只是把超时点挪了个位置。
 */
public final class FlushDefaults {

    /** 进程退出收尾的总预算（毫秒）。见类注释与 {@code bin/harness-j-stop.sh} 的 kill→kill -9 窗口。 */
    public static final long DEF_EXIT_BUDGET_MS = 3000L;

    /**
     * {@code bin/harness-j-stop.sh} 等待 SIGTERM 生效的窗口（毫秒）：脚本里是
     * {@code for _ in $(seq 1 20); do … sleep 0.25; done}，即 20 × 250ms。
     *
     * <p>把对端的数字也写成常量，是为了让 {@code ConstantGuards} 能<b>在启动期</b>断言
     * 「收尾预算 &lt; 强杀窗口」这条跨语言约束。它原先只存在于注释里，改脚本或改预算都不会有人发现
     * —— 而违约的后果不是报错，是"flush 静默被 kill -9 掐掉"，最难归因的一类数据丢失。
     * 脚本侧同步留了一行注释指向本常量。
     *
     * <p>脚本侧现在把它落实成可校验的变量（{@code STOP_TICKS × STOP_TICK_S}），乘积同时写进
     * 强杀代笔记录的 {@code totalMs}；两侧吻合由 {@code StopExitRecordTest} 断言
     * —— 光靠 C-CONST-G 不够：那只比 Java 侧两个常量，有人把脚本步长改成 0.5s（窗口实际翻倍）
     * 而忘了改这里，启动期断言照旧通过。
     */
    public static final long DEF_STOP_SIGTERM_WINDOW_MS = 5_000L;

    /**
     * 单轮 run 收尾的预算（毫秒）。
     *
     * <p>比退出预算小一个量级：run-end 只做"封观测现场 + 刷日志流"，没有 checkpoint/关库这些贵动作；
     * 而它同步跑在 run 线程的 finally 里，拖长了会推迟下一轮注入消息的自动续跑（serve 语义）。
     */
    public static final long DEF_RUN_BUDGET_MS = 800L;

    /**
     * 退出时留给"在途 run 自行收尾"的预算占 {@link #DEF_EXIT_BUDGET_MS} 的比例。
     *
     * <p>取消是协作式的（{@code Ctx.cancel} → 长循环让出 → 引擎 finally 落库 + 发 RunDone），
     * 所以必须给 run 线程留实际时间，否则它们全部由 flush 的兜底路径草草封存。
     * 但也不能全给：观测现场与 WAL checkpoint 是"无论如何都要做完"的部分。
     */
    public static final double DEF_EXIT_INFLIGHT_RATIO = 0.5;

    /**
     * 进程级事件（退出快照）写入 {@code event} 表时使用的类型名。
     *
     * <p>⚠ 这个字面量有<b>第二个写入方</b>：{@code bin/harness-j-stop.sh} 在动用 SIGKILL 之前会
     * 代笔补一条同 type 的记录（带 {@code source="stop-script"}），否则"没有退出记录"就分不清是
     * 优雅停还是强杀丢数据。改这个值必须同步改脚本里的 {@code EV_TYPE}，两侧一致性由
     * {@code StopExitRecordTest} 在构建期解析源码钉住。
     */
    public static final String EV_PROCESS_EXIT = "process_exit";

    /**
     * 读会话日志尾部做退出快照时，最多回看多少字节。
     *
     * <p>刻意读尾部字节而不是逐行数行：serve 的会话日志在长任务里能到几十 MB，
     * 全文件扫等于把 3s 退出预算押在一个报表字段上。8KB 足够取到"最后一行说了什么"。
     */
    public static final int DEF_LOG_TAIL_BYTES = 8192;

    /** 尾部那一行进 event payload 前的截断长度（日志行可能挂着巨型工具输出的一小截）。 */
    public static final int DEF_LOG_TAIL_CHARS = 220;

    /**
     * 退出记录里最多带几个会话的日志尾部。
     *
     * <p>跑了几天的 serve 攒过上百个会话，全读就是一次目录级 IO，会把几秒的收尾预算吃干。
     * 30 个已远超"同时活跃"的量级（serve 的并发 run 通常个位数）。
     */
    public static final int DEF_LOG_TAIL_MAX_SESSIONS = 30;

    /**
     * 进程级事件的归属会话 —— 它不属于任何真实会话，但事件表没有 NULL 归属的查询位。
     *
     * <p>刻意<b>不</b>在 {@code session} 表建同 id 的行：那样它会出现在侧栏会话列表里
     * （{@code /api/sessions} 按 session 表列），成为一个删不掉、点不开的假会话。只写 event 表，
     * 取证时用 {@code WHERE session_id='__process__'} 直接捞。
     */
    public static final String PROCESS_SCOPE = "__process__";

    /**
     * "不设截止"的哨兵值 —— 步骤已经处在必然要完成的收尾路径上（如 {@code close()} 内部的
     * checkpoint）时传它，语义是"这一步必须做完，不要因预算放弃"。
     *
     * <p>刻意不用 {@code Long.MAX_VALUE}：调用点会做 {@code deadline - now} 的比较，
     * 用最大值会让"是否超点"的判断依赖读者去验算溢出，而这类隐形算术正是收尾预算出 bug 的地方。
     */
    public static final long NO_DEADLINE = Long.MAX_VALUE / 4;

    /** 单步超时被跳过时在结果里落的标记（区分"没跑"与"跑挂了"）。 */
    public static final String STEP_SKIPPED_BUDGET = "skipped-budget";
    public static final String STEP_FAILED = "failed";
    public static final String STEP_DONE = "done";

    private FlushDefaults() {
    }
}
