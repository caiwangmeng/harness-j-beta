package dev.harnessj.event;

/**
 * 引擎在各生命周期节点发布的事件。[JC F-04][OC event-manifest 简化]
 */
public final class Events {

    private Events() {
    }

    public record RunStarted(String sessionId, String workDir, String prompt) implements EventBus.Event {
    }

    public record TurnStarted(String sessionId, int turn, int contextMessageCount) implements EventBus.Event {
    }

    /**
     * 每轮请求的 prompt 组成（字符数）：system / tools schema / history 三段各占多少。
     * 排障"上下文该砍哪一块"时看这个，不用猜。落 event 表，页面/CLI 均可订阅。
     * {@code ratio} = 当前 chars→tokens 动态密度（无余量原值，日志口径）。
     */
    public record PromptBudget(String sessionId, int systemChars, int toolsChars, int historyChars,
                               int messages, double ratio) implements EventBus.Event {
    }

    /**
     * 上下文窗口占用快照（页面顶部仪表的数据源，后台唯一口径，前端只做除法与上色）。
     * 口径见 {@code harness-context/ContextMeter}：锚点=最近一次实测 prompt 三桶，增量=锚点后新增文本×动态密度。
     *
     * @param phase pre_request=发请求前的预测（含未实测增量） / measured=本轮 usage 回传后的实测值
     *              / after_compact=手动 {@code /compact} 结束后按新投影重算（无 LLM step 也要让页面回落）
     * @param used  显示值（无余量）；guarded=判定值（增量含安全余量，与 Overflow 同算式）
     * @param limit 生效输入窗口（未声明为 0）；known=false 时页面显示「—」而非 0%
     * @param watermark 触发压缩的水位线（known=false 时为 0）
     */
    public record ContextWindow(String sessionId, String phase, int turn,
                                long anchorTokens, long deltaChars, long delta, long used, long guarded,
                                long limit, long watermark, boolean known, boolean estimated,
                                int messages, double ratio) implements EventBus.Event {
    }

    /**
     * 推理增量。{@code phase} 区分两个来源，UI 据此分开标注：
     * "plan" = 引擎 Phase1 慢思考（我们强制的无工具规划轮，受页面开关控制）；
     * "model" = 模型自己在行动轮吐出的 thinking 块（不受该开关控制）。
     */
    public record ThinkingDelta(String sessionId, String text, String phase) implements EventBus.Event {
        public boolean planned() {
            return "plan".equals(phase);
        }
    }

    public record TextDelta(String sessionId, String text) implements EventBus.Event {
    }

    public record MessageDone(String sessionId, String text) implements EventBus.Event {
    }

    public record ToolCallStarted(String sessionId, String callId, String name,
                                  String argsPreview) implements EventBus.Event {
    }

    public record ToolCallDone(String sessionId, String callId, String name, boolean isError, String outputPreview,
                               boolean intercepted) implements EventBus.Event {
    }

    /**
     * 高危审批请求（Human-in-the-loop 唤醒 UI）。taskId 用 ToolCallID。[JC F-17]
     *
     * <p>带 {@code askedAt/deadlineAt} 是硬性需要：Web 端要画倒计时、要判断"这条是不是已经过期"，
     * 而事件本身要落库供切回会话时重放重建——重放时若无绝对时间戳，只能画出个无期限的按钮。
     * 旧的五参构造器保留（CLI/测试无感），缺省按"此刻发起、无截止"填充。
     */
    public record PermissionAsked(String requestId, String sessionId, String tool, String resource, String reason,
                                  long askedAt, long deadlineAt) implements EventBus.Event {

        public PermissionAsked(String requestId, String sessionId, String tool, String resource, String reason) {
            this(requestId, sessionId, tool, resource, reason, System.currentTimeMillis(), 0L);
        }
    }

    /**
     * 审批终态。{@code mode} = once / always / reject / timeout / cancelled。
     *
     * <p>必须带 sessionId：SSE 侧按 sessionId 整行子串过滤（ServeCommand 的 clients filter），
     * 不带就会对所有会话广播/或被错误丢弃；前端也需要它才能把"已作废/已处理"落到具体卡片上。
     */
    public record PermissionResolved(String requestId, boolean allowed, String mode, String sessionId)
            implements EventBus.Event {

        public PermissionResolved(String requestId, boolean allowed, String mode) {
            this(requestId, allowed, mode, null);
        }
    }

    /**
     * 审批到期前的再次提醒（人在别的会话/别的窗口时，2 分钟静默超时等于必丢）。
     * 前端据此弹系统通知 + 标题闪烁；页面不在本会话时，也要能在会话列表上标出"这个会话在等你"。
     */
    public record PermissionReminder(String requestId, String sessionId, String tool, String resource,
                                     long remainingMs, long deadlineAt) implements EventBus.Event {
    }

    /**
     * question 工具：模型向人提问（与审批共用挂起-唤醒底座）。[OC question/index.ts:86-111]
     *
     * <p>askedAt/deadlineAt 必带：一次提问可能含多题，人要逐题作答，前端得显示"还剩多久"，
     * 否则用户不知道这是阻塞式的——不点完任务就一直卡着。
     */
    public record QuestionAsked(String requestId, String sessionId, String questionsJson,
                                long askedAt, long deadlineAt) implements EventBus.Event {
    }

    /**
     * 提问结束（收齐/被拒/超时）。
     *
     * <p>sessionId 必带：ServeCommand 的 SSE 按行内是否出现 {@code "sessionId"} 值来过滤订阅者，
     * 旧记录只有 (requestId, rejected) 两个字段 → 该事件被所有会话过滤掉，前端卡片永远停在
     * "待选择"（僵尸按钮）。mode ∈ {answered, rejected, timeout, cancelled}。
     */
    public record QuestionReplied(String requestId, String sessionId, boolean rejected, String mode)
            implements EventBus.Event {
    }

    /**
     * 部分作答进度：一次提问含 N 题，用户点了其中 k 题时推送，供前端显示"已答 k/N，请答完再提交"。
     */
    public record QuestionProgress(String requestId, String sessionId, int answered, int total)
            implements EventBus.Event {
    }

    /**
     * todo 全量替换通知（UI 订阅）。[OC SessionTodo.Event.Updated]
     */
    public record TodosUpdated(String sessionId, String todosJson) implements EventBus.Event {
    }

    public record ReminderInjected(String sessionId, String text) implements EventBus.Event {
    }

    public record RetryScheduled(String sessionId, int attempt, long delayMs, String reason) implements EventBus.Event {
    }

    /**
     * 压缩开始（三触发点归一后统一发这一个事件）。[详细设计 §7.3 compaction.*]
     *
     * @param reason pre_check=轮前预检 / stream_finish=流内 usage 触线 / provider_413=provider 报溢出转压缩 / manual=/compact 手动 / auto_off=配置关闭被跳过
     */
    public record CompactionStarted(String sessionId, String reason, boolean auto, boolean overflow,
                                    int turn, long promptTokens, long watermark, double ratio,
                                    int messages) implements EventBus.Event {
    }

    /**
     * 压缩结束。
     *
     * @param droppedMessages 被摘要吸收掉的消息条数（tail 之前的部分）
     * @param afterTokens     压缩后再次估算的 prompt 体量（拿不到实测时为 0）
     */
    public record CompactionFinished(String sessionId, String reason, boolean ok, long ms,
                                     long beforeTokens, long afterTokens, int droppedMessages,
                                     int tailStart, String error) implements EventBus.Event {
    }

    /** 视图整形（token 水位触发的整段掩码），排障「为什么模型看到的是这样」。 */
    public record ViewShaped(String sessionId, int watermarkTokens, int maskedMessages, int messages)
            implements EventBus.Event {
    }

    public record ErrorOccurred(String sessionId, String where, String message) implements EventBus.Event {
    }

    public record RunDone(String sessionId, String stopReason, int turns, double totalCost,
                          long inputTokens, long outputTokens, String traceFile) implements EventBus.Event {
    }

    // ---- 计时（横切采集，由 harness-observability/TimingCollector 发布；核心链路不感知）----

    /**
     * 一次工具调用的<b>权威耗时</b>：只覆盖 {@code tool.execute} 真实执行的区间，
     * 不含审批等待、不含权限拦截、不含引擎回填 observation 的开销。
     *
     * <p>为什么不用 {@code ToolCallStarted→ToolCallDone} 的时间差：那两个事件跨在权限询问两侧，
     * 差值会把「人没点批准、等了 90 秒」记成「bash 跑了 90 秒」——而这两个数恰恰是判断
     * 「该不该手工终止」时最必须分开的。
     *
     * @param sessionId  <b>归并后</b>的会话：子智能体内的调用也记到父会话，页面才看得见
     *                   （父子关系由 {@link SubagentStarted} 宣告）；顶层调用等于自身
     * @param subSession 实际执行该工具的会话；非子智能体时为 null
     * @param ms         执行耗时
     * @param ok         是否成功（isError=false）
     * @param interrupted 是否因用户点「停止」而中断（bash 会杀进程树，这段耗时属人为终止而非卡死）
     */
    public record ToolTiming(String sessionId, String subSession, String callId, String name,
                             long ms, boolean ok, boolean interrupted) implements EventBus.Event {
    }

    /**
     * 运行中工具的<b>心跳</b>：让页面在命令还没结束时就能读出「已经跑了 47s」，
     * 这是"人工决定要不要停"唯一的实时依据（服务端只能在工具结束后给出 ms）。
     *
     * <p>刻意只在工具已跑过阈值（默认 3s）后才发，且每个工具每 tick 最多一条 —— 无筛选时
     * 一次长任务的 SSE 会被心跳灌满。前端据此起表，本地继续走秒，收到本事件则以服务端值校正。
     */
    public record ToolTick(String sessionId, String subSession, String callId, String name,
                           long elapsedMs) implements EventBus.Event {
    }

    /**
     * 一次提问（run）结束时给出的<b>耗时分解</b>。四个数相加 ≈ {@code totalMs}，差额是引擎自身开销。
     *
     * <p>分解比总值更能回答「是不是死循环」：
     * {@code modelMs} 高 = 模型在反复空想；{@code toolMs} 高 = 卡在命令上（看最长的工具）；
     * {@code waitMs} 高 = 在等人（该去看审批/问题卡片，不是终止）。
     *
     * @param totalMs  用户发问到本轮收尾的墙钟时长
     * @param modelMs  {@code totalMs - toolMs - waitMs} 的残差（= 模型推理 + 引擎自身开销）
     * @param toolMs   工具执行累计（已扣除与人工挂起重叠的部分，三项互不重复）
     * @param waitMs   人工挂起累计（审批 + 提问，取挂起区间的并集）
     * @param turns    模型步数（注意与「用户提问数」不同口径，同 Session#turns）
     * @param tools    本轮工具调用次数（次数异常高 = 反复重试同一动作）
     * @param slowestName 最长那次工具的名字，直接指给「该去看哪张卡」
     * @param slowestMs  最长一次工具的耗时
     * @param interrupted 其中被用户「停止」打断的次数 —— 用来区分「命令卡死」与「我主动掐了」：
     *                    同一个 bash 反复跑且反复被停，才是真死循环；只有总时长高说明不了这点
     */
    public record RunTiming(String sessionId, long totalMs, long modelMs, long toolMs, long waitMs,
                            int turns, int tools, int interrupted, String slowestName, long slowestMs)
            implements EventBus.Event {
    }

    /**
     * 子智能体（{@code task} 工具）启动，宣告父子会话绑定。
     *
     * <p>为什么必须有这条事件而不是让采集器自己推：子会话 id 是 {@code runSubagent} 内部临时生成的，
     * 而 {@code task} 工具的 {@code before} 切面跑在<b>它之前</b> —— 那一刻采集器根本无从得知将要出现
     * 哪个子会话；等到子会话里的工具开始执行才学到映射，又晚于子会话内第一次审批（审批发生在
     * {@code tool.execute} 之前），那段人工等待就会漏记。父子关系只有引擎知道，故由引擎显式广播。
     *
     * <p>采集器据此把子会话的计时与人工挂起<b>全部归并到父会话</b>，父页面才看得见
     * 「子智能体卡在一条 find 上跑了 40 秒」。
     */
    public record SubagentStarted(String parentSessionId, String subSessionId, String description)
            implements EventBus.Event {
    }
}
