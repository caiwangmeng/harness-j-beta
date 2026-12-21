package dev.harnessj.common;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 把 {@link ConstantGuards} 的 A–F 常量不变式作为<b>构建期门禁</b>跑一遍。
 *
 * <p>判据一律<b>不写在这里</b>——唯一真源是 {@link ConstantGuards}（由它在启动时 fail-fast，
 * 见 {@code StartupGuards}）。这里若自己再写一份 if，两处必然漂移：改了常量忘改测试，
 * 或更糟——改测试去迁就写错的常量。所以只断言三件事：规则数没被人删少、零违规、地板算式没走样。
 *
 * <p>注意本层保护只在 {@code mvn test} 生效；{@code bin/harness-j.sh} 重打包打的是 {@code -DskipTests}，
 * 所以线上真正的兜底是启动期那一次校验。
 */
class ContextDefaultsInvariantTest {

    /** 规则条数下限：新增规则不该动它，被删到比这少说明有人整段清理掉了。 */
    private static final int MIN_RULES = 6;

    @Test
    void 规则表不得缩水() {
        List<InvariantRule> rules = ConstantGuards.rules();
        assertTrue(rules.size() >= MIN_RULES,
                "ConstantGuards 只剩 " + rules.size() + " 条规则（< " + MIN_RULES
                        + "）：跨常量不变式被整段删除＝启动校验静默失效");
    }

    @Test
    void 规则id不得重复且格式合规() {
        List<String> ids = ConstantGuards.rules().stream().map(InvariantRule::id).toList();
        assertEquals(ids.stream().distinct().toList(), ids, "规则 id 重复，日志里将无法区分是哪条");
        for (String id : ids) {
            assertTrue(id.startsWith("C-CONST-"), "常量规则 id 应以 C-CONST- 打头，实际 " + id
                    + "（与配置规则 G-CFG- 同前缀会让排障认错地方）");
        }
    }

    @Test
    void 常量不变式全部成立() {
        List<String> violations = new ArrayList<>();
        for (InvariantRule r : ConstantGuards.rules()) {
            InvariantRule.Violation v = r.evaluate();
            if (v != null) violations.add(v.describe());
        }
        assertTrue(violations.isEmpty(), () -> "跨常量不变式被破坏（改 DEF_ 值前先读 ConstantGuards 的注释）:\n"
                + String.join("\n", violations));
    }

    /** 有人把占位串清空/改短时，B/D/F 三条的基准会一起挪——这里确认地板确实由三段相加构成。 */
    @Test
    void 裁剪地板等于头尾加占位() {
        int expect = ContextDefaults.DEF_MASK_HEAD + ContextDefaults.DEF_MASK_TAIL
                + dev.harnessj.common.prompts.ContextPrompts.HEAD_TAIL_MARK.length();
        assertFalse(expect <= 0, "地板长度必须为正: " + expect);
        assertEquals(expect, ConstantGuards.CLIPPED_FLOOR, "CLIPPED_FLOOR 应等于 头+尾+占位串长度");
    }
}
