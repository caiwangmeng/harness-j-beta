package dev.harnessj.permission;

import dev.harnessj.schema.ToolDefinition;

import java.util.List;

/**
 * 权限决策引擎。[详细设计 §6]
 */
public interface PermissionEngine {

    Rule.Decision decide(String tool, String resource);

    /**
     * 仅查显式声明的工具规则（绕过 {@code * / *} 底色），供「缺省行为由调用方定」的卡点使用。
     * 缺省实现返回 empty＝不可配置，调用方按自身默认语义走。
     */
    default java.util.Optional<Rule.Action> explicitAction(String tool, String resource) {
        return java.util.Optional.empty();
    }

    /**
     * bash 专用：拆管道/链逐段求值，任一段 DENY 即 DENY，首个 ASK 段作为资源。[OC shell.ts:123-125]
     */
    default Rule.Decision decideCommand(String fullCommand) {
        Rule.Decision worst = Rule.Decision.allow();
        for (String seg : ShellParser.split(fullCommand)) {
            Rule.Decision d = decide("bash", seg);
            if (d.action() == Rule.Action.DENY) return d;
            if (d.action() == Rule.Action.ASK) {
                String prefix = ArityTable.prefix(seg); // always 记忆粒度建议
                return new Rule.Decision(Rule.Action.ASK, "分段 '" + seg + "' → " + d.reason() + " | 建议记忆: " + prefix);
            }
        }
        return worst;
    }

    /**
     * 记录 once/always 批准：persist=true 落 permission_saved（重启仍有效）。[OC permission/saved.ts]
     */
    void grant(String tool, String pattern, boolean persist);

    /**
     * deny 即隐藏工具：剔除被 deny+全局 遮蔽的工具，模型无从尝试。[OC permission/index.ts:204-214]
     */
    default List<ToolDefinition> filterVisible(List<ToolDefinition> tools) {
        return tools.stream()
                .filter(t -> !decide(t.name(), "*").blocked())
                .toList();
    }
}
