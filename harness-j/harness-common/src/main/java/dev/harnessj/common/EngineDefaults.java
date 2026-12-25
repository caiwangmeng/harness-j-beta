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
     * 单次 run 内<b>连续</b>几次压缩对投影视图零收益即停自动压缩（CTX-09 / R3 stall 保护）。
     *
     * <p>存在的理由：压缩若没把投影降下来，溢出判定的输入就没变，预检必然再次触线；
     * 而预检分支的 {@code continue} 发生在 {@code turn++} 之前，{@link #DEF_SAFETY_TURN_CAP}
     * 对这条循环<b>完全不计数</b> —— 于是无限自挤：实测 6 秒内 299 次压缩、主模型 0 次调用、
     * 只能靠外部终止打断（即"到阈值卡住，必须点暂停"）。
     *
     * <p>取 2 而非 1：留出"第一次因并发写入白压、第二次才生效"的余地；
     * 且只在<b>连续</b>无收益时累加，有收益即归零，故不影响长 run 里合法的多次压缩。
     */
    public static final int DEF_COMPACTION_STALL_LIMIT = 2;
    /**
     * 单次 run 内预检触发自动压缩的<b>总次数</b>上限（CTX-09 绝对兜底）。
     *
     * <p>与 {@link #DEF_COMPACTION_STALL_LIMIT} 并存的必要性：只要每轮裁掉一点点（压缩残骸
     * 也算变化），"连续无收益"就永远不成立 → "600k→599k→598k…" 仍能无限自挤，
     * 而预检的 {@code continue} 在 {@code turn++} 之前，safety_cap 对它不计数。
     * 正常压缩一轮即把投影降到水下（tail + 摘要），故 10 倍余量不会误伤。
     */
    public static final int DEF_COMPACTION_ROUNDS_CAP = 10;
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

    /**
     * 「提前交卷」检测的正文长度上限（<b>当前仅观测，不改控制流</b>）。
     *
     * <p>形状：provider 回 {@code stop}（end_turn）+ 本步零工具 + 正文短于本值 + 本 run 此前
     * 已执行过工具 —— 即模型说了句计划（「让我看一下 X。」）就自行交卷，把会话停在半路上。
     *
     * <p><b>200 是实测断层，不是拍的</b>（本地库 23 条 stop+零工具+有正文的样本，正类标签=
     * 其后真人不得不发「继续」）：命中样本 27/62/84/94/130 字符，正常收口的下一条量级是
     * 1430/1503/1649/1995/2016/2315…，200 落在两者之间的空档里。
     * 相邻的干扰样本是 177/179（首轮纯应答，未出过工具）与 219/298（说明了理由的收工），
     * 前者由 {@code toolSteps>0} 挡掉，后者由本阈值挡掉。
     *
     * <p><b>不设下界</b>：{@code chars==0}（Phase1 吐了计划句、Phase2 一个字没吐）恰是最该
     * 救的形状。也<b>不用文本启发式</b>（"以冒号结尾"之类）——6 条催更样本<b>全部以「。」
     * 结尾</b>，语法上是完整句子，启发式一条都抓不住。
     *
     * <p>局限必须记住：n=23 / 正类 6，全部来自同一后端模型的"长链路排查"类任务；且它依赖
     * 该模型「把征询句挂在长篇正文之后」的习惯 —— 实测 len≤200 里征询句为 0 条是<b>运气
     * 而非结构</b>。故启用补发前必须先做征询句豁免，见 文档/提前交卷-nudge-副作用分析.md。
     */
    public static final int DEF_PREMATURE_STOP_MAX_CHARS = 200;

    /**
     * 「提前交卷」补发（nudge）次数上限。必须封顶：每次补发都是一整个请求，
     * 无上限会从「静默停住」变成「空转烧钱」—— {@link #DEF_TRUNCATION_RESUME_LIMIT}
     * 就是因为没这个上限实测空转到 safety_cap(5000) 才停。
     */
    public static final int DEF_PREMATURE_STOP_NUDGE_LIMIT = 1;

    private EngineDefaults() {
    }
}
