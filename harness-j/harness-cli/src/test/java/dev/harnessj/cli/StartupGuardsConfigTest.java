package dev.harnessj.cli;

import dev.harnessj.common.InvariantRule;
import dev.harnessj.engine.EngineConfig;
import dev.harnessj.schema.ModelLimit;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link StartupGuards} 的压缩配置规则表。
 *
 * <p>这里刻意<b>不去断言"默认配置全过"</b>了事——那种测试挡不住最典型的失效：规则被写成
 * 永远返回 {@code null}（比如判据取反、或引用了根本不参与运算的字段），于是启动校验"绿得毫无意义"。
 * 所以每条 FATAL 都造一个<b>确定越界</b>的输入，断言它确实报出来。
 *
 * <p>只调包级 {@code configRules}，绝不调 {@code checkConfigOrDie}——后者会 {@code System.exit}，
 * 把整个 surefire JVM 带走，表现为一堆模块莫名消失而不是失败。
 */
class StartupGuardsConfigTest {

    private static final ModelLimit WINDOW = new ModelLimit(200_000, 0, 8_192);

    /** 默认生效值 + 正常窗口：不该有任何违规（真报出来就说明规则写错了，或默认值被改坏）。 */
    @Test
    void 默认配置零违规() {
        assertEquals(List.of(), violations(EngineConfig.Compaction.defaults(), WINDOW),
                "内置默认 compaction 自相矛盾——这些默认值是随代码发布的，启动即被自己的校验拦下");
    }

    @Test
    void 水位不低于摘要触发线应报G_CFG_2() {
        // 水位比例 0.75 ≥ threshold 0.6 → 视图轨永远轮不到（摘要先触发）。
        var c = new EngineConfig.Compaction(true, 0, 0, true, 0.6, 2, 0.10, 0.20, 0, 0, 0.75, 2, 0.2);
        assertTrue(ids(cRules(c, WINDOW)).contains("G-CFG-2"),
                "view_watermark_ratio ≥ threshold 未被拦：水位高于触发线＝这条轨成死代码");
        // 比例本身不在 (0,1] 也要拦（0 会让水位恒为下限，形同关闭视图轨）。
        var zero = new EngineConfig.Compaction(true, 0, 0, true, 0.6, 2, 0.10, 0.20, 0, 0, 0.0, 2, 0.2);
        assertTrue(ids(cRules(zero, WINDOW)).contains("G-CFG-2"), "view_watermark_ratio=0 未被拦");
    }

    @Test
    void tail软目标高于上限应报G_CFG_3() {
        assertTrue(ids(cRules(tail(0.50, 0.20, 0.6, 2, 0.2), WINDOW)).contains("G-CFG-3"),
                "tail_budget_ratio > tail_ceiling_ratio 未被拦：ceiling 恒等压制 budget");
    }

    @Test
    void 比例为0或越界应报G_CFG_3与G_CFG_5() {
        // tailBudget=0（尾部保护区清零）+ pruneProtect=0（保护区塌成 1 token）
        Set<String> hit = ids(cRules(tail(0.0, 0.20, 0.6, 2, 0.0), WINDOW));
        assertTrue(hit.contains("G-CFG-3"), "tail_budget_ratio=0 未被拦: " + hit);
        assertTrue(hit.contains("G-CFG-5"), "prune_protect_ratio=0 未被拦: " + hit);
    }

    @Test
    void tail绝对值口径应报G_CFG_4() {
        // budgetTokens > ceilingTokens 与 ceiling ≥ usable 都是 WARN（有兜底，但配反了值得看一眼）
        var c = new EngineConfig.Compaction(true, 0, 0, true, 0.6, 2, 0.10, 0.20, 90_000, 50_000, 0.30, 2, 0.2);
        List<InvariantRule.Violation> vs = evalAll(cRules(c, WINDOW));
        assertTrue(vs.stream().anyMatch(v -> v.rule().id().equals("G-CFG-4")),
                "tail_budget_tokens > tail_ceiling_tokens 未报: " + describe(vs));
        assertTrue(vs.stream().allMatch(v -> v.severity() == InvariantRule.Severity.WARN),
                "绝对值口径配反不该阻断启动: " + describe(vs));
    }

    @Test
    void threshold越界应报G_CFG_1() {
        assertTrue(ids(cRules(tail(0.10, 0.20, 1.5, 2, 0.2), WINDOW)).contains("G-CFG-1"),
                "threshold=1.5 未被拦：摘要永不触发，窗口只能靠溢出报错收场");
        // threshold=0 是「关闭比例口径」的合法语义，不该被 G-CFG-1 或 G-CFG-2 误伤。
        assertTrue(!ids(cRules(tail(0.10, 0.20, 0.0, 2, 0.2), WINDOW)).contains("G-CFG-1"),
                "threshold=0 是文档认可的关闭态，不该报 FATAL");
    }

    @Test
    void 预留吃满窗口应报G_CFG_9() {
        var c = new EngineConfig.Compaction(true, 300_000, 0, true, 0.6, 2, 0.10, 0.20, 0, 0, 0.30, 2, 0.2);
        assertTrue(ids(cRules(c, WINDOW)).contains("G-CFG-9"),
                "reserved ≥ usable 未被拦：窗口被预留吃满，没有留给历史的位置");
    }

    @Test
    void 未声明窗口与越界绝对值应降级为告警() {
        var c = new EngineConfig.Compaction(true, 0, 999_999, true, 0.6, 2, 0.10, 0.20, 0, 0, 0.30, 0, 0.2);
        List<InvariantRule.Violation> vs = evalAll(cRules(c, null));
        Set<String> warn = vs.stream().filter(v -> v.severity() == InvariantRule.Severity.WARN)
                .map(v -> v.rule().id()).collect(Collectors.toSet());
        assertTrue(warn.contains("G-CFG-7"), "view_protect_turns=0 该告警（被 Compactor 夹回 1＝配置无效）: " + warn);
        assertTrue(warn.contains("G-CFG-8"), "limit=null 该告警（usable 走兜底窗口）: " + warn);
        assertTrue(warn.contains("G-CFG-6"), "preserve_recent ≥ usable 该告警（prune 轨等于关闭）: " + warn);
        // 这三条都有兜底逻辑接住，升级为 FATAL 会因为"没声明 limit"就拒绝启动——过于激进。
        assertTrue(vs.stream().noneMatch(v -> v.severity() == InvariantRule.Severity.FATAL),
                "以上三条不得是 FATAL，否则正常的小配置会被拒绝启动: " + describe(vs));
    }

    /** 规则表缩水（被人整段删掉）时启动校验会静默失去保护。 */
    @Test
    void 规则表不得缩水且id唯一() {
        List<InvariantRule> rules = cRules(EngineConfig.Compaction.defaults(), WINDOW);
        assertTrue(rules.size() >= 9, "configRules 只剩 " + rules.size() + " 条（<9）：有人删了校验");
        List<String> ids = rules.stream().map(InvariantRule::id).toList();
        assertEquals(ids.stream().distinct().toList(), ids, "规则 id 重复，日志无法指认是哪条");
        for (String id : ids) {
            assertTrue(id.startsWith("G-CFG-"), "配置规则 id 应以 G-CFG- 打头（与常量规则 C-CONST- 区分）: " + id);
        }
    }

    // ---- helpers ----

    /** 以默认值为底，只改尾部/水位/保护区这几个判据相关的入参。 */
    private static EngineConfig.Compaction tail(double budget, double ceiling, double threshold,
                                                int protectTurns, double pruneProtect) {
        return new EngineConfig.Compaction(true, 0, 0, true, threshold, 2, budget, ceiling,
                0, 0, 0.30, protectTurns, pruneProtect);
    }

    private static List<InvariantRule> cRules(EngineConfig.Compaction c, ModelLimit lim) {
        return StartupGuards.configRules(c, lim);
    }

    private static List<InvariantRule.Violation> evalAll(List<InvariantRule> rules) {
        List<InvariantRule.Violation> out = new ArrayList<>();
        for (InvariantRule r : rules) {
            InvariantRule.Violation v = r.evaluate();
            if (v != null) out.add(v);
        }
        return out;
    }

    private static Set<String> ids(List<InvariantRule> rules) {
        return evalAll(rules).stream().map(v -> v.rule().id()).collect(Collectors.toSet());
    }

    private static List<String> violations(EngineConfig.Compaction c, ModelLimit lim) {
        return describe(evalAll(cRules(c, lim)));
    }

    private static List<String> describe(List<InvariantRule.Violation> vs) {
        return vs.stream().map(InvariantRule.Violation::describe).toList();
    }
}
