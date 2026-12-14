package dev.harnessj.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelConfigTest {

    private static final String GLOBAL = """
            {
              "$schema": "https://harness-j.dev/schema/harness.json",
              "provider": {
                "bailian": {
                  "npm": "@ai-sdk/anthropic",
                  "options": { "baseURL": "https://gw/apps/anthropic/v1", "apiKey": "{env:HOME}" },
                  "models": {
                    "auto": { "name": "Auto", "limit": { "context": 1000000, "output": 393216 } },
                    "flash": { "limit": { "context": 1000000, "output": 65536 } }
                  }
                }
              },
              "model": "bailian/auto",
              "small_model": "bailian/flash",
              "mcp": { "browse": { "type": "local", "command": ["browse", "mcp"] } }
            }
            """;

    @Test
    void 解析opencode风格并绑定provider_model(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("harness.json");
        Files.writeString(f, GLOBAL);
        ModelConfig mc = ModelConfig.load(List.of(f));

        assertTrue(mc.hasProvider("bailian"));
        ModelConfig.Binding def = mc.def();
        assertEquals("bailian/auto", def.ref());
        assertEquals("anthropic", def.protocol());                 // 由 npm 推断
        assertEquals("https://gw/apps/anthropic/v1", def.baseUrl());
        assertEquals(System.getenv("HOME"), def.apiKey());         // {env:HOME} 展开
        assertEquals(1_000_000, def.limit().context());
        assertEquals(393_216, def.limit().output());

        assertEquals("bailian/flash", mc.small().ref());
        assertEquals(65_536, mc.small().limit().output());
        assertEquals("bailian/auto", mc.resolve("auto").ref());    // 裸 model 名
        assertEquals("bailian/auto", mc.resolve("bailian").ref()); // 单段 provider → 首个模型
        assertEquals(List.of("bailian/auto", "bailian/flash"), mc.refs());
        assertNull(mc.resolve("nope/x"));
        assertEquals("openai", ModelConfig.load(List.of(openai(dir))).def().protocol()); // 兼容协议
    }

    @Test
    void 项目配置深覆盖全局配置(@TempDir Path dir) throws Exception {
        Path g = dir.resolve("global.json");
        Files.writeString(g, GLOBAL);
        Path p = dir.resolve("project.json");
        Files.writeString(p, """
                {
                  // 注释与尾逗号都要能吃下
                  "model": "bailian/flash",
                  "provider": { "local": { "npm": "@ai-sdk/openai-compatible",
                    "options": { "baseURL": "http://localhost:11434/v1", "apiKey": "none" },
                    "models": { "qwen": {} } } },
                }
                """);
        ModelConfig mc = ModelConfig.load(List.of(g, p));

        assertEquals("bailian/flash", mc.def().ref());             // 顶层 model 被覆盖
        assertEquals("bailian/auto", mc.resolve("bailian/auto").ref()); // 全局 provider/models 仍在
        assertEquals("anthropic", mc.resolve("bailian/auto").protocol());
        assertTrue(mc.hasProvider("local"));
        assertEquals("openai", mc.inProvider("local", "qwen").protocol());
        assertEquals("bailian/flash", mc.small().ref());            // 全局 small_model 未被覆盖仍生效
    }

    @Test
    void permission与compaction节按层级合并(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("harness.json");
        Files.writeString(f, """
                {
                  "provider": {
                    "p": {
                      "npm": "@ai-sdk/anthropic",
                      "options": { "baseURL": "https://x/v1", "apiKey": "k" },
                      "permission": { "bash": { "sudo *": "ask" }, "write": "deny" },
                      "compaction": { "auto": true, "reserved": 20000, "prune": true },
                      "models": {
                        "big": { "limit": { "context": 1000, "output": 100 } },
                        "strict": { "limit": { "context": 1000, "output": 100 },
                          "permission": { "bash": { "*": "deny" } },
                          "compaction": { "auto": false, "preserve_recent_tokens": 1000 } }
                      }
                    }
                  },
                  "permission": [ { "read": { "*.env": "ask" } }, { "task": "allow" } ],
                  "compaction": { "reserved": 5000, "preserve_recent_tokens": 40000 }
                }
                """);
        ModelConfig mc = ModelConfig.load(List.of(f));
        ModelConfig.Binding big = mc.resolve("p/big");
        ModelConfig.Binding strict = mc.resolve("p/strict");

        // 顶层数组 + provider 层都展开，且顺序为 顶层 < provider < model
        List<String> flat = big.permission().stream().map(r -> r.tool() + "|" + r.pattern() + "|" + r.action()).toList();
        assertTrue(flat.contains("read|*.env|ask"), "顶层数组条目应在: " + flat);
        assertTrue(flat.contains("task|*|allow"));
        assertTrue(flat.contains("edit|*|deny"), "write 别名应归一到 edit: " + flat);
        assertTrue(flat.contains("bash|sudo *|ask"));
        assertEquals(flat.size() + 1, strict.permission().size());
        ModelConfig.PermissionRule last = strict.permission().get(strict.permission().size() - 1);
        assertEquals("bash", last.tool());    // model 层排在最后＝优先级最高
        assertEquals("*", last.pattern());
        assertEquals("deny", last.action());

        // compaction：model 覆盖 provider 覆盖顶层；未声明字段沿用上层
        assertEquals(20000, big.compaction().reserved());
        assertEquals(40000, big.compaction().preserveRecentTokens());
        assertEquals(Boolean.TRUE, big.compaction().auto());
        assertEquals(Boolean.FALSE, strict.compaction().auto());
        assertEquals(1000, strict.compaction().preserveRecentTokens());
        assertEquals(Boolean.TRUE, strict.compaction().prune());
    }

    @Test
    void compaction解析_threshold与tail比例按层深覆盖(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("harness.json");
        Files.writeString(f, """
                {
                  "provider": { "p": {
                    "npm": "@ai-sdk/anthropic",
                    "options": { "baseURL": "https://x/v1", "apiKey": "k" },
                    "compaction": { "threshold": 0.6, "protect_last_turns": 3,
                      "tail_budget_ratio": 0.1, "tail_ceiling_ratio": 0.2, "tail_ceiling_tokens": 20000,
                      "view_watermark_ratio": 0.3, "view_protect_turns": 4 },
                    "models": {
                      "big": { "limit": { "context": 1000, "output": 100 } },
                      "tight": { "limit": { "context": 1000, "output": 100 },
                        "compaction": { "threshold": 0.35, "protect_last_turns": 1,
                          "tail_budget_ratio": 0.05, "tail_ceiling_tokens": 8000, "view_protect_turns": 1 } }
                    }
                  } },
                  "model": "p/big"
                }
                """);
        ModelConfig mc = ModelConfig.load(List.of(f));
        ModelConfig.Binding big = mc.resolve("p/big");
        ModelConfig.Binding tight = mc.resolve("p/tight");

        assertEquals(0.6, big.compaction().threshold());
        assertEquals(3, big.compaction().protectLastTurns());
        assertEquals(0.1, big.compaction().tailBudgetRatio());
        assertEquals(0.2, big.compaction().tailCeilingRatio());
        assertEquals(20000, big.compaction().tailCeilingTokens());
        assertEquals(0.3, big.compaction().viewWatermarkRatio());
        assertEquals(4, big.compaction().viewProtectTurns());
        // model 层覆盖 provider 层（未声明字段沿用上层）
        assertEquals(0.35, tight.compaction().threshold());
        assertEquals(1, tight.compaction().protectLastTurns());
        assertEquals(0.05, tight.compaction().tailBudgetRatio());
        assertEquals(0.2, tight.compaction().tailCeilingRatio());        // 上层继承
        assertEquals(8000, tight.compaction().tailCeilingTokens());       // 覆盖 20000
        assertEquals(0.3, tight.compaction().viewWatermarkRatio());       // 上层继承
        assertEquals(1, tight.compaction().viewProtectTurns());           // 覆盖 4
    }

    private static Path openai(Path dir) throws Exception {
        Path f = dir.getParent().resolve("openai.json");
        Files.writeString(f, """
                { "provider": { "ds": { "npm": "@ai-sdk/openai-compatible",
                  "options": { "baseURL": "https://api.deepseek.com/v1", "apiKey": "k" },
                  "models": { "deepseek-chat": {} } } }, "model": "ds/deepseek-chat" }
                """);
        return f;
    }

    @Test
    void 查找链_pointed排他_项目向上到git_root(@TempDir Path tmp) throws Exception {
        Path home = tmp.resolve("home");
        Path repo = tmp.resolve("repo");
        Path sub = repo.resolve("packages/app");
        Files.createDirectories(home.resolve(".harness/config"));
        Files.createDirectories(home.resolve(".config/harness"));
        Files.createDirectories(sub.resolve("config"));
        Files.createDirectories(repo.resolve(".git"));
        Files.writeString(home.resolve(".harness/config/harness.json"), "{\"model\":\"global/gm\",\"provider\":{}}");
        Files.writeString(home.resolve(".config/harness/harness.json"), "{\"model\":\"legacy/gm\",\"provider\":{}}");
        Files.writeString(repo.resolve("harness.json"), "{\"model\":\"root/rm\"}");
        Files.writeString(sub.resolve("config/harness.json"), "{\"model\":\"leaf/lm\"}");
        Files.writeString(sub.resolve("only.json"), "{\"model\":\"x/y\"}");

        List<Path> chain = ModelConfig.files(sub, home, null);
        // 全局在最前，仓库根次之，最贴近 cwd 的最后（后者覆盖）；新路径晚于旧路径（新赢）
        assertTrue(chain.indexOf(home.resolve(".config/harness/harness.json"))
                < chain.indexOf(home.resolve(".harness/config/harness.json")));
        assertEquals("global/gm", ModelConfig.load(List.of(
                home.resolve(".config/harness/harness.json"),
                home.resolve(".harness/config/harness.json"))).defaultRef());
        assertTrue(chain.indexOf(home.resolve(".harness/config/harness.json"))
                < chain.indexOf(repo.resolve("harness.json")));
        assertTrue(chain.indexOf(repo.resolve("harness.json"))
                < chain.indexOf(sub.resolve("config/harness.json")));
        assertEquals("leaf/lm", ModelConfig.load(chain).defaultRef());
        // git root 之外的祖先不再向上找（除全局配置在 home 下）
        assertTrue(chain.stream().allMatch(p -> p.startsWith(repo) || p.startsWith(home)));
        // pointed 排他：只用它，不合并全局/项目
        assertEquals("x/y", ModelConfig.load(ModelConfig.files(sub, home, sub.resolve("only.json").toString()))
                .defaultRef());
    }

    @Test
    void file占位与内联content覆盖(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("key.txt"), "sk-from-file\n");
        Path f = dir.resolve("harness.json");
        Files.writeString(f, """
                { "provider": { "p": { "npm": "@ai-sdk/anthropic",
                  "options": { "baseURL": "https://x/v1", "apiKey": "{file:%s}" },
                  "models": { "m": { "limit": { "context": 1000, "output": 10 } } } } },
                  "model": "p/m" }
                """.formatted(dir.resolve("key.txt")));
        ModelConfig mc = ModelConfig.load(List.of(f),
                "{ \"model\": \"p/m\", \"provider\": { \"p\": { \"options\": { \"baseURL\": \"https://y/v1\" } } } }");
        ModelConfig.Binding b = mc.def();
        assertEquals("sk-from-file", b.apiKey());
        assertEquals("https://y/v1", b.baseUrl());   // $HARNESS_CONFIG_CONTENT 深覆盖内层字段
        assertEquals(10, b.limit().output());        // 未被覆盖的部分保留
    }
}
