package dev.harnessj.permission;

import dev.harnessj.common.PermissionDefaults;
import java.util.List;
import java.util.Map;

/**
 * 命令→token 数表，决定 always 审批的记忆粒度：`git checkout main` 记为 "git checkout *" 而非整条命令。
 * [OC permission/arity.ts][详细设计 §6.3]
 */
public final class ArityTable {

    /**
     * 二词前缀优先命中。
     */
    private static final List<String> TWO_WORD = List.of(
            "git checkout", "git commit", "git push", "git pull", "git add", "git config",
            "docker compose", "docker run", "docker exec",
            "npm run", "npm install", "npx --yes", "pip install", "uv pip",
            "systemctl start", "systemctl stop", "systemctl restart", "systemctl reload",
            "kubectl get", "kubectl apply", "kubectl delete",
            "apt-get install", "brew install");

    /**
     * 单词默认 arity。
     */
    private static final Map<String, Integer> ONE_WORD = Map.ofEntries(
            Map.entry("git", 2), Map.entry("npm", 2), Map.entry("pnpm", 2), Map.entry("yarn", 2),
            Map.entry("pip", 2), Map.entry("cargo", 2), Map.entry("go", 2), Map.entry("mvn", 2),
            Map.entry("brew", 2), Map.entry("apt-get", 2), Map.entry("docker", 2), Map.entry("kubectl", 2),
            Map.entry("systemctl", 2), Map.entry("nginx", 1), Map.entry("rm", 1), Map.entry("mv", 1),
            Map.entry("cp", 1), Map.entry("sudo", 2));

    private ArityTable() {
    }

    /**
     * 返回审批建议前缀 pattern，如 "git checkout *"。
     */
    public static String prefix(String segment) {
        String[] tok = segment.trim().split("\\s+");
        if (tok.length == 0) return segment + " *";
        if (tok.length >= 2) {
            String two = tok[0] + " " + tok[1];
            if (TWO_WORD.contains(two)) return two + " *";
        }
        int n = ONE_WORD.getOrDefault(tok[0], PermissionDefaults.DEF_ARITY_DEFAULT);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(n, tok.length); i++) {
            if (i > 0) sb.append(' ');
            sb.append(tok[i]);
        }
        return sb + " *";
    }
}
