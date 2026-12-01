package dev.harnessj.common.prompts;

/**
 * 引擎层发给模型/用户的提示与注入文本。
 */
public final class EnginePrompts {

    /** 压缩降级后续跑指令（发给模型）。 */
    public static final String COMPACT_CONTINUE = SummaryPrompts.COMPACT_CONTINUE;
    /** 子智能体报告 XML 包裹：%s = 报告。 */
    public static final String TASK_REPORT_WRAP =
            "<task id=\"%s\" state=\"completed\">\n%s\n</task>";
    /** doom_loop 审批文案（给人看）：%d = 连续尝试次数。 */
    public static final String DOOM_LOOP_ASK = "同一调用已连续尝试 %d 次，是否继续？";
    /** doom_loop 拦截注入（发给模型）：%d = 次数。 */
    public static final String DOOM_LOOP_BLOCKED =
            "操作被 doom_loop 拦截 (ERR_DOOM_LOOP): 已 %d 次相同调用被叫停，请改变策略而非重试。";
    /** 权限策略拒绝前缀。 */
    public static final String PERM_DENIED_PREFIX = "命令被权限策略拒绝: ";
    /** 人工拒绝前缀。 */
    public static final String HUMAN_REJECTED_PREFIX = "人工拒绝该命令: ";
    /** 子智能体无输出。 */
    public static final String SUB_NO_OUTPUT = "(子智能体无输出)";

    private EnginePrompts() {
    }
}
