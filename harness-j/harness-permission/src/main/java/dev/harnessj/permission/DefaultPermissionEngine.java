package dev.harnessj.permission;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 配置规则 + session 运行时覆写（后者优先，findLast）。[OC config.ts + session.setPermission]
 */
public final class DefaultPermissionEngine implements PermissionEngine {

    private final RuleSet base;
    private final List<Rule> overrides = new CopyOnWriteArrayList<>();
    /**
     * persist=true 的 always 授权回调（cli 绑定到 store.saveGrant）。
     */
    private volatile java.util.function.BiConsumer<String, String> savedHook = (t, p) -> {
    };

    public DefaultPermissionEngine(RuleSet base) {
        this.base = base;
    }

    /**
     * 带持久化授权的构造：saved 为重启载入的 (tool,pattern)。[OC permission_saved]
     */
    public DefaultPermissionEngine(RuleSet base, List<String[]> saved,
                                   java.util.function.BiConsumer<String, String> saveHook) {
        this.base = base;
        if (saveHook != null) this.savedHook = saveHook;
        if (saved != null) {
            // 老库 grant_row 无主键、saveGrant 又是裸 INSERT，载入时可能带几十行重复
            // （实测 68 行仅 5 种唯一值）。这里按 (tool,pattern) 收拢，避免 overrides 一开始就虚胖。
            for (String[] g : saved) {
                if (g == null || g.length < 2 || g[0] == null || g[1] == null) continue;
                boolean dup = overrides.stream()
                        .anyMatch(o -> o.tool().equalsIgnoreCase(g[0]) && o.pattern().equals(g[1]));
                if (!dup) overrides.add(new Rule(g[0], g[1], Rule.Action.ALLOW));
            }
        }
    }

    public void onGrant(java.util.function.BiConsumer<String, String> hook) {
        this.savedHook = hook;
    }

    @Override
    public Rule.Decision decide(String tool, String resource) {
        RuleSet merged = new RuleSet().merge(base);
        for (Rule r : overrides) merged.add(r);
        return merged.evaluate(tool, resource);
    }

    /**
     * 配置层（harness.json permission 节）与运行时 always 授权都算显式规则。
     */
    @Override
    public java.util.Optional<Rule.Action> explicitAction(String tool, String resource) {
        java.util.Optional<Rule.Action> over = lastExplicit(overrides, tool, resource);
        return over.isPresent() ? over : base.explicitAction(tool, resource);
    }

    private static java.util.Optional<Rule.Action> lastExplicit(Iterable<Rule> rs, String tool, String resource) {
        Rule hit = null;
        for (Rule r : rs) {
            if (r.tool().equalsIgnoreCase(tool) && RuleSet.matchPattern(r.pattern(), resource)) hit = r;
        }
        return java.util.Optional.ofNullable(hit).map(Rule::action);
    }

    @Override
    public void grant(String tool, String pattern, boolean persist) {
        // 同 (tool,pattern) 只留一条：旧实现无脑 append，重复点"总是允许"会让 overrides
        // 线性膨胀，且每次 decide 都要重复合成 RuleSet（decide 里 new RuleSet().merge(base)
        // 再逐条 add，规则越多这条热路径越慢）。后写赢语义不受影响——同键重加本就等价。
        Rule r = new Rule(tool, pattern, Rule.Action.ALLOW);
        overrides.removeIf(o -> o.tool().equalsIgnoreCase(tool) && o.pattern().equals(pattern));
        overrides.add(r);
        if (persist) savedHook.accept(tool, pattern);
    }

    public void denyNow(String tool) {
        // 同 grant：先去同键再加，避免重复调用堆出等价规则（后写赢语义不变）。
        overrides.removeIf(o -> o.tool().equalsIgnoreCase(tool) && o.pattern().equals("*"));
        overrides.add(new Rule(tool, "*", Rule.Action.DENY));
    }
}
