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
}
