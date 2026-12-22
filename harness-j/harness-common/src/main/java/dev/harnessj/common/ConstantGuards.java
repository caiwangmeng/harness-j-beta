package dev.harnessj.common;

import dev.harnessj.common.prompts.ContextPrompts;

import java.util.List;

/**
 * {@code DEF_*} 常量之间的<b>跨常量不变式</b>（规则 A–F）。
 *
 * <p>为什么这里是唯一真源、而 {@code ContextDefaultsInvariantTest} 不再自己写一遍判据：
 * 两处各写一份必然漂移——改了常量忘了改测试，或更糟，改了测试去迁就写错的常量。
 * 测试现在只做一件事：<b>跑本类全部规则，断言零违规</b>（见 ContextDefaultsInvariantTest）。
 *
 * <p>为什么放在 harness-common：本模块只有 JDK + harness-log 依赖（{@code DependencyGateTest} 有门禁），
 * 而 {@link ContextDefaults} 与 {@link ContextPrompts} 都在这里，规则必须和被约束的常量同层，
 * 否则启动校验本身要等到装配阶段才跑得起来，来不及在 {@code main} 最前面 fail-fast。
 *
 * <p>这些规则<b>不依赖任何运行期输入</b>（不读盘、不读环境变量），所以调用方可以在
 * 日志/配置都还没准备好的时刻就执行它们。
 */
public final class ConstantGuards {

    private ConstantGuards() {
    }

    /** 保护区掐头去尾后的<b>恒定长度</b>：头 + 占位 + 尾，与原文多长无关（见 {@code Compactor.maskText}）。 */
    public static final int CLIPPED_FLOOR = ContextDefaults.DEF_MASK_HEAD
            + ContextDefaults.DEF_MASK_TAIL
            + ContextPrompts.HEAD_TAIL_MARK.length();

    /** 全部常量不变式。新增一条 = 加一行，不改控制流。 */
    public static List<InvariantRule> rules() {
        return List.of(
                // A 保护区必须比远期宽容，否则「视图整形保护区」这个词名不副实。
                InvariantRule.fatal("C-CONST-A", "保护区 cap 须 > 远期掩码阈值", () -> {
                    int cap = ContextDefaults.DEF_PROTECT_TOOLCAP;
                    int thr = ContextDefaults.DEF_TOOL_RESULT_MASK_THRESHOLD;
                    // 两把尺子量的是不同操作：远期触发「整段掩码」（近乎全丢），保护区只触发「削中段留头尾」。
                    // cap ≤ 阈值会让同一条输出"在近期被砍得更狠"，保护逻辑等于反向生效。
                    return cap > thr ? null
                            : "cap=" + cap + " 未大于 掩码阈值=" + thr + "，保护区反而比远期更激进";
                }),

                // B 净收益：被裁样本不能裁完反而变长。（A∧F 已蕴含本条，独立留着是为了只调 cap 时
                //    报错直指「越裁越长」，不必让人回头推 A 和 F。）
                InvariantRule.fatal("C-CONST-B", "保护区 cap 须 > 裁剪地板，否则越裁越长", () ->
                        ContextDefaults.DEF_PROTECT_TOOLCAP > CLIPPED_FLOOR
                                ? null
                                : "cap=" + ContextDefaults.DEF_PROTECT_TOOLCAP + " ≤ 裁剪后恒定长度 "
                        + CLIPPED_FLOOR + "（头" + ContextDefaults.DEF_MASK_HEAD + "+尾"
                        + ContextDefaults.DEF_MASK_TAIL + "+占位" + ContextPrompts.HEAD_TAIL_MARK.length()
                        + "），刚过线的输出是负优化"),

                // C 全表唯一会真抛异常的一条：Compactor.maskText 直接 substring(0,HEAD)/substring(len-TAIL)，
                //    而受害样本最短可低至 cap+1。
                InvariantRule.fatal("C-CONST-C", "MASK_HEAD/MASK_TAIL 须 < cap，否则 substring 越界", () -> {
                    int cap = ContextDefaults.DEF_PROTECT_TOOLCAP;
                    if (ContextDefaults.DEF_MASK_HEAD >= cap) {
                        return "MASK_HEAD=" + ContextDefaults.DEF_MASK_HEAD + " ≥ cap=" + cap;
                    }
                    if (ContextDefaults.DEF_MASK_TAIL >= cap) {
                        return "MASK_TAIL=" + ContextDefaults.DEF_MASK_TAIL + " ≥ cap=" + cap;
                    }
                    return null;
                }),

                // D 摘要取样窗口不能比留在 prompt 里的还窄，否则"送摘要的比现场看到的还少"。
                InvariantRule.warn("C-CONST-D", "摘要取样上限须 > 裁剪地板", () ->
                        ContextDefaults.DEF_SUMMARY_TOOL_SAMPLE_CHARS > CLIPPED_FLOOR
                                ? null
                                : "SUMMARY_TOOL_SAMPLE_CHARS=" + ContextDefaults.DEF_SUMMARY_TOOL_SAMPLE_CHARS
                        + " ≤ 裁剪地板 " + CLIPPED_FLOOR + "：被掐头去尾留在 body 的输出，摘要却看不全"),

                // E 防手滑：0 会让「len > 0」恒真 → 全量无差别掩码；负数更隐蔽（子串位置直接错乱）。
                InvariantRule.fatal("C-CONST-E", "裁剪/掩码类阈值须为正数", () -> {
                    StringBuilder bad = new StringBuilder();
                    nonPositive(bad, "DEF_TOOL_RESULT_MASK_THRESHOLD", ContextDefaults.DEF_TOOL_RESULT_MASK_THRESHOLD);
                    nonPositive(bad, "DEF_PROTECT_TOOLCAP", ContextDefaults.DEF_PROTECT_TOOLCAP);
                    nonPositive(bad, "DEF_MASK_HEAD", ContextDefaults.DEF_MASK_HEAD);
                    nonPositive(bad, "DEF_MASK_TAIL", ContextDefaults.DEF_MASK_TAIL);
                    nonPositive(bad, "DEF_SUMMARY_TOOL_SAMPLE_CHARS", ContextDefaults.DEF_SUMMARY_TOOL_SAMPLE_CHARS);
                    return bad.isEmpty() ? null : bad.toString();
                }),

                // F 整段抹掉是比"削中段保留 2414"更激进的一档，触发线必须明显高于那个保留量。
                InvariantRule.fatal("C-CONST-F", "远期掩码阈值须 > 裁剪地板", () -> {
                    int thr = ContextDefaults.DEF_TOOL_RESULT_MASK_THRESHOLD;
                    return thr > CLIPPED_FLOOR ? null
                            : "掩码阈值=" + thr + " ≤ 裁剪地板 " + CLIPPED_FLOOR
                                    + "：远期会把总量还不如保护区保留值的输出抹成 34 字符存根";
                }),

                // G 跨语言约束：JVM 侧的退出收尾预算必须严格小于 stop 脚本等 SIGTERM 的窗口。
                //    相等也不行 —— 脚本是"轮询到进程消失"，收尾刚好跑满窗口时最后一轮 sleep 之后
                //    立刻 kill -9，checkpoint 与退出快照会被掐在写入中途（SQLite 主库可能留下半截 WAL）。
                //    违约的表现不是报错而是"偶尔少数据"，所以只能在启动期拦，不能靠注释自觉。
                InvariantRule.fatal("C-CONST-G", "退出收尾预算须 < stop 脚本的 SIGTERM 窗口", () -> {
                    long budget = FlushDefaults.DEF_EXIT_BUDGET_MS;
                    long window = FlushDefaults.DEF_STOP_SIGTERM_WINDOW_MS;
                    return budget < window ? null
                            : "DEF_EXIT_BUDGET_MS=" + budget + " 未小于 DEF_STOP_SIGTERM_WINDOW_MS=" + window
                                    + "（差值须 > 0，否则 harness-j-stop.sh 会在 flush 中途 kill -9）";
                }),

                // H 退出预算的切分必须两半都能用：在途 run 那半为 0 = 取消形同虚设（flush 直接
                //    兜底封存，正在写半截的 tool part 会以"运行中"状态永久留在库里）；
                //    自留那半为 0 = 观测现场与 WAL checkpoint 抢不到时间。
                InvariantRule.warn("C-CONST-H", "退出预算的在途占比须落在开区间 (0,1)", () -> {
                    double ratio = FlushDefaults.DEF_EXIT_INFLIGHT_RATIO;
                    return (ratio > 0 && ratio < 1) ? null
                            : "DEF_EXIT_INFLIGHT_RATIO=" + ratio + " 不在 (0,1)，退出收尾会偏废一侧";
                }),

                // I 单轮收尾预算不得吃掉退出预算：run-end 同步跑在 run 线程的 finally 里，
                //    若它比整个进程退出窗口还长，"每轮都收一次"就会把 stop 的强杀点提前触发。
                InvariantRule.warn("C-CONST-I", "单轮收尾预算须 < 退出收尾预算", () -> {
                    long run = FlushDefaults.DEF_RUN_BUDGET_MS;
                    long exit = FlushDefaults.DEF_EXIT_BUDGET_MS;
                    return run < exit ? null : "DEF_RUN_BUDGET_MS=" + run + " ≥ DEF_EXIT_BUDGET_MS=" + exit;
                })
        );
    }

    /** 非正即追加一条到 sb：0 会让「len &gt; 0」恒真＝无差别生效，负数还会让子串位置错乱。 */
    private static void nonPositive(StringBuilder sb, String name, int value) {
        if (value > 0) return;
        if (!sb.isEmpty()) sb.append("; ");
        sb.append(name).append('=').append(value);
    }
}
