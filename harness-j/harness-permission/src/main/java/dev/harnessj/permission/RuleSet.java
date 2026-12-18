package dev.harnessj.permission;

import java.util.ArrayList;
import java.util.List;

/**
 * 有序规则集，后写赢（findLast 遮蔽）。[OC permission/index.ts:28-38][详细设计 §6.1]
 *
 * <p>wildcard：{@code *}→{@code .*}，{@code ?}→{@code .}；尾缀 " X *" 特例匹配裸 X。
 */
public final class RuleSet {

    private static final dev.harnessj.log.Log log = dev.harnessj.log.Logs.get(RuleSet.class);

    private final List<Rule> rules = new ArrayList<>();

    public static RuleSet defaults() {
        RuleSet rs = new RuleSet();
        rs.add(new Rule("*", "*", Rule.Action.ALLOW));                    // YOLO 底色
        rs.add(new Rule("read", "*.env", Rule.Action.ASK));                // 敏感文件 [OC agent.ts]
        rs.add(new Rule("read", "*.env.*", Rule.Action.ASK));
        rs.add(new Rule("bash", "rm *", Rule.Action.ASK));
        rs.add(new Rule("bash", "sudo *", Rule.Action.ASK));
        rs.add(new Rule("bash", "kill *", Rule.Action.ASK));
        rs.add(new Rule("bash", "systemctl *", Rule.Action.ASK));
        rs.add(new Rule("web_fetch", "file://*", Rule.Action.DENY));  // 网页抓取不得读本地文件
        rs.add(new Rule("web_fetch", "http://localhost*", Rule.Action.ASK));
        rs.add(new Rule("web_fetch", "http://127.*", Rule.Action.ASK));
        rs.add(new Rule("edit", "*", Rule.Action.ALLOW));                  // 本地 YOLO；生产改 ASK
        return rs;
    }

    public static RuleSet yolo() {
        RuleSet rs = new RuleSet();
        rs.add(new Rule("*", "*", Rule.Action.ALLOW));
        return rs;
    }

    private static boolean matchTool(String pat, String tool) {
        return pat.equals("*") || pat.equalsIgnoreCase(tool);
    }

    static boolean matchPattern(String pattern, String resource) {
        if (resource == null) resource = "";
        if (pattern.equals("*")) return true;
        // 特例：尾缀 " *" → 也匹配裸前缀（"git *" 匹配 "git"）。[OC wildcard.ts:3-13]
        String regex = wildcardToRegex(pattern);
        return resource.matches(regex);
    }

    private static String wildcardToRegex(String glob) {
        StringBuilder re = new StringBuilder();
        boolean trailingSpaceStar = glob.endsWith(" *");
        String base = trailingSpaceStar ? glob.substring(0, glob.length() - 2) : glob;
        for (int i = 0; i < base.length(); i++) {
            char c = base.charAt(i);
            switch (c) {
                case '*' -> re.append(".*");
                case '?' -> re.append('.');
                default -> re.append(java.util.regex.Pattern.quote(String.valueOf(c)));
            }
        }
        if (trailingSpaceStar) {
            re.append("( .*)?"); // 裸命令或带参数均可
        }
        return re.toString();
    }

    public RuleSet add(Rule r) {
        rules.add(r);
        return this;
    }

    /**
     * 追加一个 ruleset（其规则优先级更高，覆盖前面）。
     */
    public RuleSet merge(RuleSet other) {
        rules.addAll(other.rules);
        return this;
    }

    /**
     * 应用 harness.json 的 {@code permission} 节：{@code [tool, pattern, allow|ask|deny]} 有序条目，
     * 同 tool+pattern 的旧规则先摘除再追加（即配置层覆盖内置默认，后者赢）。[详细设计 §6.1/§9]
     *
     * @return 实际生效的条目数（非法 action 会被跳过）
     */
    public int applyPermission(List<String[]> entries) {
        if (entries == null) return 0;
        int applied = 0;
        for (String[] e : entries) {
            if (e == null || e.length < 3 || e[0] == null || e[1] == null) continue;
            Rule.Action act;
            try {
                act = Rule.Action.valueOf(e[2].strip().toUpperCase());
            } catch (IllegalArgumentException bad) {
                log.warn("忽略非法 permission action（应为 allow|ask|deny）tool={} pattern={} action={}", e[0], e[1], e[2]);
                continue;
            }
            rules.removeIf(r -> r.tool().equalsIgnoreCase(e[0]) && r.pattern().equals(e[1]));
            rules.add(new Rule(e[0], e[1], act));
            applied++;
        }
        return applied;
    }

    public List<Rule> rules() {
        return List.copyOf(rules);
    }

    /**
     * <b>只认显式声明的工具规则</b>：{@code tool} 必须精确相等，故 YOLO 底色那条
     * {@code "*"/"*"} 不参与——用于「缺省行为由调用方决定、配置想改才改」的场景
     * （如 doom_loop：没写规则时仍按引擎默认的拦停走，写了才覆盖）。
     * 用 {@link #evaluate} 拿到的会是底色的 ALLOW，等于配置没写就悄悄关掉防护。
     */
    public java.util.Optional<Rule.Action> explicitAction(String tool, String resource) {
        Rule hit = null;
        for (Rule r : rules) {
            if (r.tool().equalsIgnoreCase(tool) && matchPattern(r.pattern(), resource)) hit = r;
        }
        return java.util.Optional.ofNullable(hit).map(Rule::action);
    }

    /**
     * tool + resource 求值。默认 ALLOW。
     */
    public Rule.Decision evaluate(String tool, String resource) {
        Rule hit = null;
        for (Rule r : rules) {
            if (matchTool(r.tool(), tool) && matchPattern(r.pattern(), resource)) {
                hit = r; // findLast：继续遍历，最后命中者赢
            }
        }
        if (hit == null) return Rule.Decision.allow();
        return new Rule.Decision(hit.action(), "规则 " + hit.tool() + "/" + hit.pattern() + " → " + hit.action());
    }
}
