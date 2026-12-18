package dev.harnessj.common;

/**
 * 评测（BenchmarkRunner）默认值。
 */
public final class EvalDefaults {

    /** setup/validate 脚本执行超时（秒）。 */
    public static final int DEF_SCRIPT_TIMEOUT_SEC = 30;
    /** 内置用例默认轮数上限。 */
    public static final int DEF_CASE_MAX_TURNS = 8;
    /** 报告用例名列宽。 */
    public static final int DEF_REPORT_NAME_WIDTH = 28;

    private EvalDefaults() {
    }
}
