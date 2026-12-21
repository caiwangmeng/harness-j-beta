package dev.harnessj.common;

/**
 * 引擎/Agent 层默认值：模型窗口、轮数、审批超时、安全阀等。
 */
public final class EngineDefaults {

    /**
     * 默认模型上下文窗口（tokens）。
     */
    public static final int DEF_CONTEXT_WINDOW = 1_000_000;
    /**
     * 默认模型输出上限（tokens）。
     */
    public static final int DEF_MODEL_OUTPUT_LIMIT = 384_000;
    /**
     * 未声明窗口时的兜底上下文窗口（tokens）。
     */
    public static final int DEF_FALLBACK_CONTEXT_WINDOW = 128_000;
    /**
     * 溢出/摘要预留输出空间上限（tokens）。
     */
    public static final int DEF_RESERVED_OUTPUT_TOKENS = 40_000;
    /**
     * maxTurns=0 表示无硬上限。
     */
    public static final int DEF_MAX_TURNS_UNLIMITED = 0;
    /**
     * 高危审批等待上限（毫秒）。
     *
     * <p>旧值 120s 隐含"人就在终端前秒答"的假设，Web 多会话并行下必然踩空：SSE 事件按会话
     * 过滤（ServeCommand 的 clients filter），页面停在别的会话就收不到本会话的审批，
     * 两分钟一到判超时 → blocked → 整轮工作作废（实测扔掉过 33 轮 / 53 轮）。
     * 现按"人可以走开"取值，并在到期前发 PermissionReminder 提醒。
     * 可由 harness.json 的 engine.approval_timeout_ms 覆盖。
     */
    public static final long DEF_APPROVAL_TIMEOUT_MS = 900_000L;
    /**
     * 提问等待上限（毫秒）。与审批同取值：一次 question 可含 N 题，人要逐题读选项再答，
     * 旧的 120s（CliDefaults 遗留值）在多题下必然踩空，而超时=这一轮白跑。
     * 可由环境变量 HARNESS_QUESTION_TIMEOUT_MS 覆盖。
     */
    public static final long DEF_QUESTION_TIMEOUT_MS = 900_000L;
    /**
     * 审批到期前多久再提醒一次（前端据此弹系统通知 / 标题闪烁）。
     */
    public static final long DEF_APPROVAL_REMIND_LEAD_MS = 60_000L;
    /**
     * 主循环无限循环保险上限（轮）。
     */
    public static final int DEF_SAFETY_TURN_CAP = 5000;
    /**
     * 单次 run 内 provider 报溢出（413）后走压缩路径的最大恢复次数；超限显式失败（CTX-02）。
     */
    public static final int DEF_OVERFLOW_RECOVERY_LIMIT = 1;
    /**
     * 事件/UI 预览截断长度（字符）。
     */
    public static final int DEF_PREVIEW_CHARS = 150;
    /**
     * 子智能体默认最大轮数。
     */
    public static final int DEF_SUBAGENT_MAX_TURNS = 10;
    /**
     * 主 agent 默认名。
     */
    public static final String DEF_PRIMARY_AGENT_NAME = "build";
    /**
     * 子智能体默认名/权限档。
     */
    public static final String DEF_SUBAGENT_NAME = "explore";
    /**
     * 默认权限档。
     */
    public static final String DEF_PERMISSION_PROFILE = "default";
    /**
     * 子会话 id 前缀。
     */
    public static final String DEF_SUB_SESSION_PREFIX = "sub-";
    /**
     * 数据目录名。
     */
    public static final String DEF_DATA_DIR = ".harness";
    /**
     * 子注册表截断目录名。
     */
    public static final String DEF_SUB_DIR = ".harness";
    /**
     * stopReason 字面量。
     */
    public static final String DEF_STOP_NATURAL = "natural";
    public static final String DEF_STOP_MAX_TURNS = "max_turns";
    public static final String DEF_STOP_BLOCKED = "blocked";
    public static final String DEF_STOP_SAFETY_CAP = "safety_cap";
    public static final String DEF_STOP_CANCELLED_PREFIX = "cancelled:";
    public static final String DEF_STOP_LLM_ERROR_PREFIX = "llm_error:";
    public static final String DEF_STOP_ERROR_PREFIX = "error:";
    /**
     * 外力截断（max_tokens 触顶 / SSE 掐流）且续跑已达上限后的收口<b>前缀</b>。
     * 与 {@code cancelled:}/{@code llm_error:}/{@code error:} 同风格，后接具体收口值
     * （{@code truncated:length} / {@code truncated:stream-truncated}），便于分档排查。
     * 不复用 natural：那正是"半句话被当成答完、事后查不出原因"的源头。
     */
    public static final String DEF_STOP_TRUNCATED_PREFIX = "truncated:";
    /** 截断后自动补发的次数上限（防止空转烧钱：每次补发都是一整个请求）。 */
    public static final int DEF_TRUNCATION_RESUME_LIMIT = 2;

    private EngineDefaults() {
    }
}
