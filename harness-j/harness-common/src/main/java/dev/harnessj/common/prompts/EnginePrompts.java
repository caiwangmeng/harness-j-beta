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
    /**
     * doom_loop 拦停注入（发给模型）。%s = 工具名，%d = 已连续重复且输出未变的次数。
     *
     * <p>旧文案只说"请改变策略而非重试"，实测模型据此做的是<b>换写法</b>而非换假设
     * （改用 grep 工具 / 把命令塞进 write_file 脚本再 bash），指纹照旧累加，且它在
     * 连拦 6 次后直接 {@code finish=stop} 把半途任务收了口（第二天才暴露成"为什么又停了"）。
     * 所以这里给三件旧文案没给的东西：可验证的硬证据（同参数+同输出）、具体出路、
     * 以及"不得借此收口"的明确禁令。
     */
    public static final String DOOM_LOOP_STALLED =
            "操作被拦截 (ERR_DOOM_LOOP): 「%s」已连续 %d 次用完全相同的参数执行，且每次返回内容一字未改。"
                    + "同一输入必然得到同一输出——再跑一次不会推进任务。\n"
                    + "这不是权限问题，不需要人工确认，也不要靠改写命令形式绕过（换脚本名/换工具但没换假设，"
                    + "属于重复而没解决任何事）。请从中选一条真出路：\n"
                    + "  1) 该前提可能不成立（文件/路径/服务不存在、条件不满足）——直接承认并说明，改走别的证据链；\n"
                    + "  2) 需要的是「变化」——先制造变化再重试（等待、改参数、或换信息来源）；\n"
                    + "  3) 已有足够信息得出结论——据此收口，但必须交付完整产物。\n"
                    + "禁止：因为被拦就把半途任务就此结束。缺的那步要么换路做掉，要么明确告之用户做不到。";
    /** 空转拦停超预算后的整轮终止说明（发给模型/用户，stopReason 用）。 */
    public static final String DOOM_LOOP_ABORTED =
            "整轮终止: 同一空转模式连续拦停 %d 次，模型未改变假设，继续跑只会重复烧预算。";
    /** 权限策略拒绝前缀。 */
    public static final String PERM_DENIED_PREFIX = "命令被权限策略拒绝: ";
    /** 人工拒绝前缀。 */
    public static final String HUMAN_REJECTED_PREFIX = "人工拒绝该命令: ";
    /** 子智能体无输出。 */
    public static final String SUB_NO_OUTPUT = "(子智能体无输出)";

    private EnginePrompts() {
    }
}
