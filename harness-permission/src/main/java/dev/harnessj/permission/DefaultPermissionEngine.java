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
            for (String[] g : saved) overrides.add(new Rule(g[0], g[1], Rule.Action.ALLOW));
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

    @Override
    public void grant(String tool, String pattern, boolean persist) {
        overrides.add(new Rule(tool, pattern, Rule.Action.ALLOW));
        if (persist) savedHook.accept(tool, pattern);
    }

    public void denyNow(String tool) {
        overrides.add(new Rule(tool, "*", Rule.Action.DENY));
    }
}
