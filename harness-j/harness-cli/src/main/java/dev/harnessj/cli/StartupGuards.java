package dev.harnessj.cli;

import dev.harnessj.common.ConstantGuards;
import dev.harnessj.common.InvariantRule;
import dev.harnessj.engine.EngineConfig;
import dev.harnessj.log.Log;
import dev.harnessj.log.Logs;
import dev.harnessj.schema.ModelLimit;

import java.util.ArrayList;
import java.util.List;

/**
 * 启动期校验入口：把「必须成立的关系」集中成规则表，在<b>任何引擎循环之前</b>跑一遍，
 * 违反 FATAL 级就一条 error log 指认是哪条规则、然后整进程退出（exit 2，沿用 {@link Main} 的配置错误码）。
 *
 * <p>为什么要从 {@code main} 里跑，而不是只留单测：{@code bin/harness-j.sh} 每次重启打的都是
 * {@code mvn clean package -DskipTests}——surefire 压根不执行，测试里锁得再死，
 * 对线上启动<b>零保护</b>。写错的阈值不会让构建变红，只会让压缩策略静默退化（该留的被裁、
 * 该裁的越裁越长、甚至 {@code substring} 越界）。这里就是那条运行期的兜底。
 *
 * <p>分两阶段，顺序不能合并：
 * <ol>
 *   <li>{@link #checkConstantsOrDie()} —— 只依赖 {@code DEF_*} 编译期常量（见 {@link ConstantGuards}），
 *       不读盘不读环境，故能在日志/配置都没就绪的 {@code main} 最前面执行；</li>
 *   <li>{@link #checkConfigOrDie} —— 依赖 harness.json 层级合并<b>之后</b>的生效值，只能在
 *       {@code Assemble.build} 算出 {@code EngineConfig} 之后跑（那是常量与配置的唯一合并点）。</li>
 * </ol>
 *
 * <p><b>新增校验规则就往 {@link #configRules} 加一行</b>，不要往 {@code Main}/{@code Assemble} 里塞 if。
 * 规则本身（契约）在 harness-common 的 {@link InvariantRule}，这样契约层规则能被纯 JDK 模块的单测复用。
 */
public final class StartupGuards {

    private static final Log log = Logs.get(StartupGuards.class);

    /** 校验不过的退出码，与 {@code Main} 的「配置错误」同口径（2 = 用法/配置问题，非运行时故障）。 */
    public static final int EXIT_CONFIG = 2;

    private StartupGuards() {
    }

    // ---- 阶段一：编译期常量 ----

    /** 常量不变式（A–F，唯一真源在 {@link ConstantGuards}）。有 FATAL 违规即打日志并退出。 */
    public static void checkConstantsOrDie() {
        enforce("常量不变式", ConstantGuards.rules());
    }

    // ---- 阶段二：运行期生效配置 ----

    /**
     * 压缩配置的不变式。入参是 {@code EngineConfig}（常量已被 harness.json 覆盖完）而不是
     * {@code ModelConfig.CompactionCfg}——后者字段全装箱、null 只表示"该层未声明"，
     * 拿它校验会漏掉"显式配了个非法值"这一整类，而那恰恰是最需要拦的。
     *
     * @param compaction 生效的压缩配置
     * @param limit      生效的模型窗口（可为 null：未声明，走兜底窗口）
     */
    public static void checkConfigOrDie(EngineConfig.Compaction compaction, ModelLimit limit) {
        if (compaction == null) return;   // bench/部分子命令可能不装配压缩配置，无值可校验
        enforce("压缩配置", configRules(compaction, limit));
    }

    /** 规则表。命名前缀 G-CFG-，与常量规则 C-CONST- 区分，日志里一眼看出该查代码还是查配置。 */
    static List<InvariantRule> configRules(EngineConfig.Compaction c, ModelLimit limit) {
        int usable = c.usable(limit);
        return List.of(
                // 摘要触发线：文档口径是 0=关闭比例口径（合法），>1=永远触不到（等于关掉且骗人）。
                InvariantRule.fatal("G-CFG-1", "compaction.threshold 须落在 [0,1]", () -> {
                    double t = c.threshold();
                    return (t < 0 || t > 1) ? "threshold=" + t
                            + "（>1 摘要永不触发，窗口只能靠溢出报错收场；<0 无意义）" : null;
                }),

                // 视图水位须低于摘要触发线，否则视图轨永远轮不到——摘要先跑，这条轨成了死代码。
                InvariantRule.fatal("G-CFG-2", "view_watermark_ratio 须 < threshold", () -> {
                    double r = c.viewWatermarkRatio(), t = c.threshold();
                    if (r <= 0 || r > 1) {
                        return "view_watermark_ratio=" + r + " 不在 (0,1]，usable×ratio 算不出有效水位";
                    }
                    // threshold=0 表示比例口径已关闭，此时"水位 < 触发线"这条比较不成立，不拦。
                    if (t > 0 && r >= t) {
                        return "view_watermark_ratio=" + r + " ≥ threshold=" + t
                                + "：视图整形永远轮不到（摘要轨先触发），水位实际=" + c.viewWatermark(limit);
                    }
                    return null;
                }),

                // tail 软目标不得高于 ceiling 上限；两者都是 usable 的比例，越界即预算失真。
                InvariantRule.fatal("G-CFG-3", "tail_budget_ratio ≤ tail_ceiling_ratio 且都在 (0,1]", () -> {
                    double b = c.tailBudgetRatio(), g = c.tailCeilingRatio();
                    if (b <= 0 || b > 1 || g <= 0 || g > 1) {
                        return "tailBudgetRatio=" + b + " / tailCeilingRatio=" + g + " 不在 (0,1]";
                    }
                    return b <= g ? null
                            : "tail_budget_ratio=" + b + " > tail_ceiling_ratio=" + g
                            + "：软目标高于上限，ceiling 会恒等压制 budget";
                }),

                // 绝对值口径（>0 时覆盖比例）同样要自洽，否则配了个反的比没配更糟。
                InvariantRule.warn("G-CFG-4", "tail 绝对预算 tokens 须 budget ≤ ceiling 且 < usable", () -> {
                    int b = c.tailBudgetTokens(), g = c.tailCeilingTokens();
                    if (b <= 0 || g <= 0) return null;   // 只有一边显式配了绝对值，比较无意义
                    if (b > g) return "tail_budget_tokens=" + b + " > tail_ceiling_tokens=" + g;
                    return g > usable ? "tail_ceiling_tokens=" + g + " ≥ usable=" + usable + "（等于不设上限）" : null;
                }),

                // prune 保护区比例：Compactor/Prune 侧只有 max(1,…) 兜底，配成 ≤0 会把历史砍到 1 token。
                InvariantRule.fatal("G-CFG-5", "prune_protect_ratio 须落在 (0,1]", () -> {
                    double r = c.pruneProtectRatio();
                    return (r <= 0 || r > 1) ? "prune_protect_ratio=" + r + " → 保护区塌成 1 token，"
                            + "prune 轨会把候选历史几乎砍光" : null;
                }),

                // 绝对保护区大于整个可用窗口 = prune 永远找不到候选，等于静默关掉 prune 轨。
                InvariantRule.warn("G-CFG-6", "preserve_recent_tokens 不宜 ≥ usable", () ->
                        c.preserveRecentTokens() >= usable && c.preserveRecentTokens() > 0
                                ? "preserve_recent_tokens=" + c.preserveRecentTokens() + " ≥ usable=" + usable
                                + "：prune 保护区覆盖全窗口，prune 轨等于关闭" : null),

                // Compactor 用 max(1,protectTurns) 夹住，写 0 不会报错——只会毫无作用。
                InvariantRule.warn("G-CFG-7", "view_protect_turns 须 ≥ 1", () ->
                        c.viewProtectTurns() < 1 ? "view_protect_turns=" + c.viewProtectTurns()
                                + " 会被 Compactor 夹回 1，配置无效" : null),

                // 窗口没声明：usable 退到兜底窗口，压缩节奏与真实模型可能差一个量级（静默失真）。
                InvariantRule.warn("G-CFG-8", "模型窗口应显式声明", () ->
                        limit == null || (limit.context() <= 0 && limit.input() <= 0)
                                ? "limit 未声明 → usable 按兜底窗口 " + usable
                                + " 计算，与真实模型窗口可能严重不符（请在 harness.json 写 provider.models.*.limit）"
                                : null),

                // 预留吃满窗口：usable 被夹到 0 再退兜底，整条预算口径失真。
                InvariantRule.fatal("G-CFG-9", "reserved 须 < usable", () ->
                        c.reserved(limit) >= usable
                                ? "reserved=" + c.reserved(limit) + " ≥ usable=" + usable
                                + "（cfg reserved=" + c.reservedTokens() + "）：窗口被预留吃满，没有留给历史的位置"
                                : null)
        );
    }

    // ---- 执行 ----

    /**
     * 跑完<b>全部</b>规则再决定去留（不是遇错即走）：一次启动就把所有问题一起报出来，
     * 免得改一条重启一次、三轮以后才发现第二条。
     */
    private static void enforce(String phase, List<InvariantRule> rules) {
        List<InvariantRule.Violation> fatal = new ArrayList<>();
        int checked = 0;
        for (InvariantRule r : rules) {
            checked++;
            InvariantRule.Violation v = r.evaluate();
            if (v == null) continue;
            if (v.severity() == InvariantRule.Severity.FATAL) {
                fatal.add(v);
            } else {
                log.warn("启动校验[{}] 告警 {}", phase, v.describe());
            }
        }
        if (!fatal.isEmpty()) {
            for (InvariantRule.Violation v : fatal) {
                // 每条单独一行 error，规则 id 必带——"哪条不通过"是这条日志的全部价值。
                log.error("启动校验[{}] 不通过 {}", phase, v.describe());
            }
            // 镜像到 stderr：日志实现未绑定/级别被压低/serve 的 stdout 被重定向时，前台仍看得见。
            System.err.println("!! 启动校验失败（" + phase + "），" + fatal.size() + "/" + checked + " 条 FATAL 不通过：");
            for (InvariantRule.Violation v : fatal) {
                System.err.println("!!   " + v.describe());
            }
            System.err.flush();
            System.exit(EXIT_CONFIG);
        }
        log.debug("启动校验[{}] 全部通过（{} 条）", phase, checked);
    }
}
