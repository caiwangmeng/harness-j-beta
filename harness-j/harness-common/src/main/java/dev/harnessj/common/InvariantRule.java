package dev.harnessj.common;

/**
 * 一条<b>启动期不变式</b>：某个必须成立的关系（常量之间、或配置项之间），由挂载的探针现场判定。
 *
 * <p>为什么做成可枚举的数据、而不是一堆 {@code assert} 或就地 {@code if-throw}：
 * <ul>
 *   <li>{@code assert} 不带 {@code -ea} 就是 no-op，等于没写；</li>
 *   <li>{@code -DskipTests} 下 JUnit 断言根本不执行——而 {@code bin/harness-j.sh} 的重打包正是这条命令，
 *       所以"测试里锁住了"对线上启动毫无保护；</li>
 *   <li>就地 throw 会让第一条失败把后面的检查全带走，一次启动只看得见一个错。</li>
 * </ul>
 * 做成规则列表后，启动校验能<b>一次跑完全部规则、把所有违规一起报出来</b>，且每条自带 id，
 * 日志里能直接指认"到底是哪条不通过"。新增一条 = 往列表里加一行，不动任何控制流。
 *
 * <p>本类只是<b>契约</b>（纯 JDK，留在 harness-common）。具体规则分两处登记，按"是否依赖运行期输入"切分：
 * {@link ConstantGuards#rules()}（编译期 {@code DEF_*} 常量之间的不变式，本模块内）；
 * 以及 harness-cli 的 {@code StartupGuards.configRules}（harness.json 层级合并后的生效值不变式——
 * 只有 cli 模块同时看得见常量与配置，依赖方向是 cli → common，反向不可达）。
 */
public record InvariantRule(String id, String title, Severity severity, Checker checker) {

    /** 失败后果分级——决定它有没有权阻断启动。 */
    public enum Severity {
        /** 必须退出：继续跑会静默产出错误行为，或迟早抛异常。 */
        FATAL,
        /** 只告警：有兜底逻辑接住，或属于"可疑"而非"非法"，值得看一眼但不该拦启动。 */
        WARN
    }

    /**
     * 判定探针。
     *
     * @return {@code null} 表示通过；非空即失败详情，<b>必须带上实际值</b>——否则日志只能说
     *         "某条不通过"，排查还得回来读源码，这条日志就白打了。
     */
    @FunctionalInterface
    public interface Checker {
        String check();
    }

    public static InvariantRule fatal(String id, String title, Checker checker) {
        return new InvariantRule(id, title, Severity.FATAL, checker);
    }

    public static InvariantRule warn(String id, String title, Checker checker) {
        return new InvariantRule(id, title, Severity.WARN, checker);
    }

    /**
     * 执行探针。
     *
     * @return 违规事实；通过返回 {@code null}。探针自身抛异常<b>按违规处理</b>——
     *         规则写错（比如引用了被重构挪走的常量）绝不能被静默当成"通过"。
     */
    public InvariantRule.Violation evaluate() {
        String detail;
        try {
            detail = checker.check();
        } catch (RuntimeException | Error e) {
            return new Violation(this, "探针自身异常，未能判定："
                    + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        return detail == null ? null : new Violation(this, detail);
    }

    /** 一条规则的违规事实。 */
    public record Violation(InvariantRule rule, String detail) {

        public Severity severity() {
            return rule.severity();
        }

        /** 单行文本 {@code [FATAL][规则ID] 标题 — 详情}，日志与异常消息共用一份，避免两处漂移。 */
        public String describe() {
            return "[" + rule.severity() + "][" + rule.id() + "] " + rule.title() + " — " + detail;
        }
    }
}
