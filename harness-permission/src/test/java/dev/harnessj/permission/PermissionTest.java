package dev.harnessj.permission;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PermissionTest {

    @Test
    void wildcardTrailingMatchesBareCommand() {
        assertTrue(RuleSet.matchPattern("git *", "git"));
        assertTrue(RuleSet.matchPattern("git *", "git commit -m x"));
        assertFalse(RuleSet.matchPattern("git *", "github"));
    }

    @Test
    void findLastShadows() {
        RuleSet rs = new RuleSet().add(new Rule("bash", "rm *", Rule.Action.DENY))
                .add(new Rule("bash", "rm -rf /tmp/*", Rule.Action.ALLOW));
        assertEquals(Rule.Action.ALLOW, rs.evaluate("bash", "rm -rf /tmp/a").action()); // 后写赢
        assertEquals(Rule.Action.DENY, rs.evaluate("bash", "rm /etc/x").action());
    }

    @Test
    void shellSplit() {
        assertEquals(3, ShellParser.split("git add . && rm -f x | grep y").size());
        assertEquals(2, ShellParser.split("echo 'a && b' ; ls").size()); // 引号内的 && 不拆
    }

    @Test
    void arityPrefix() {
        assertEquals("git checkout *", ArityTable.prefix("git checkout main"));
        assertEquals("rm *", ArityTable.prefix("rm -rf /tmp/x"));
    }

    @Test
    void decideCommandAnyDeny() {
        RuleSet rs = new RuleSet().add(new Rule("*", "*", Rule.Action.ALLOW))
                .add(new Rule("bash", "rm *", Rule.Action.DENY));
        var eng = new DefaultPermissionEngine(rs);
        Rule.Decision d = eng.decideCommand("echo hi && rm -rf /");
        assertEquals(Rule.Action.DENY, d.action());
    }

    /** harness.json 的 permission 节：覆盖内置默认、同 tool+pattern 只留最后一条、非法 action 丢弃。 */
    @Test
    void applyPermissionOverridesDefaults() {
        RuleSet rs = RuleSet.defaults();                       // 内置：read/*.env → ASK
        int n = rs.applyPermission(List.of(
                new String[]{"read", "*.env", "allow"},       // 覆盖同一条
                new String[]{"bash", "git push*", "deny"},    // 新增
                new String[]{"edit", "*", "sometimes"}));     // 非法 action → 忽略
        assertEquals(2, n);
        assertEquals(Rule.Action.ALLOW, rs.evaluate("read", "/x/.env").action());
        assertEquals(Rule.Action.DENY, rs.evaluate("bash", "git push origin main").action());
        assertEquals(Rule.Action.ASK, rs.evaluate("bash", "sudo rm x").action()); // 内置规则仍在
        assertEquals(1, rs.rules().stream().filter(r -> r.tool().equals("read") && r.pattern().equals("*.env")).count());
    }
}
