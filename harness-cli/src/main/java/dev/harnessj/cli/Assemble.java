package dev.harnessj.cli;

import dev.harnessj.common.CliDefaults;
import dev.harnessj.engine.AgentEngine;
import dev.harnessj.engine.EngineConfig;
import dev.harnessj.event.EventBus;
import dev.harnessj.llm.LlmClient;
import dev.harnessj.llm.MockLlmClient;
import dev.harnessj.llm.RetryPolicy;
import dev.harnessj.llm.RetryingLlmClient;
import dev.harnessj.llm.provider.AnthropicClient;
import dev.harnessj.llm.provider.OpenAICompatClient;
import dev.harnessj.observability.CostTracker;
import dev.harnessj.permission.*;
import dev.harnessj.snapshot.ShadowGit;
import dev.harnessj.snapshot.SnapshotHook;
import dev.harnessj.store.InMemorySessionStore;
import dev.harnessj.store.SessionStore;
import dev.harnessj.store.SqliteSessionStore;
import dev.harnessj.tool.ToolRegistry;
import dev.harnessj.tool.Truncate;
import dev.harnessj.tool.builtin.*;
import dev.harnessj.tool.mcp.McpLoader;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 纯手工装配（详细设计 §0 装配序列的完整版）：Provider→Retrying→CostTracker→Store(SQLite/内存)→
 * Registry(八件套工具+MCP)→Permission(grants 持久化)→Snapshot→Compaction→Engine。零框架。
 */
public final class Assemble {

    private static java.util.Map<String, String> fileVars;

    private Assemble() {
    }

    public static App build(Options o) {
        EventBus bus = new EventBus();
        Path workDir = o.dir != null ? o.dir : Path.of(System.getProperty("user.dir"));
        Path dataDir = workDir.resolve(CliDefaults.DEF_DATA_DIR);
        try {
            Files.createDirectories(dataDir);
        } catch (Exception ignore) {
        }

        // 2. Session（记忆容器）：SQLite 持久化优先，--mem 用内存。
        SessionStore store = o.memoryOnly
                ? new InMemorySessionStore()
                : new SqliteSessionStore(dataDir.resolve(CliDefaults.DEF_DB_FILE));

        // 1. Provider（大脑）→ Retrying → CostTracker。
        String[] pa = resolveProvider(o);
        LlmClient provider = "anthropic".equals(pa[0])
                ? new AnthropicClient(pa[1], pa[2], promptCacheOn())
                : new OpenAICompatClient(pa[1], pa[2]);
        if (o.scriptedClient != null) provider = o.scriptedClient;
        LlmClient llm = new CostTracker(new RetryingLlmClient(provider, RetryPolicy.defaults()), store);

        // 4. Registry：四原语 + glob/grep 语义并入 bash/find（工具预算制 P1）+ todo/question/skill/task。
        ToolRegistry registry = new ToolRegistry(new Truncate(dataDir));
        registry.register(new ReadTool());
        registry.register(new WriteTool());
        registry.register(new EditTool());
        registry.register(new BashTool());
        registry.register(new TodoTool(new dev.harnessj.tool.gateway.TodoSink() {
            @Override
            public void save(String sessionId, String todosJson) {
                store.saveTodos(sessionId, todosJson);
            }

            @Override
            public String load(String sessionId) {
                return store.loadTodos(sessionId);
            }
        }));
        QuestionManager questions = new QuestionManager(bus);
        registry.register(new QuestionTool((id, sid, qs) -> questions.ask(dev.harnessj.ctx.Ctx.background(), id, sid, qs, CliDefaults.DEF_QUESTION_TIMEOUT_MS)));
        registry.register(new ReadSkillTool());
        registry.register(new WebFetchTool());   // P0：网页抓取收口（替代 bash curl 试探）
        TaskTool taskTool = new TaskTool();
        registry.register(taskTool);
        int mcpCount = McpLoader.loadInto(registry, workDir);
        if (mcpCount > 0) System.out.println("[mcp] 已接入 " + mcpCount + " 个远端工具");

        // 权限：默认集 + 载入持久化 always 授权。
        RuleSet rules = o.yolo ? RuleSet.yolo() : RuleSet.defaults();
        DefaultPermissionEngine permission = new DefaultPermissionEngine(rules, store.loadGrants(), store::saveGrant);
        ApprovalManager approvals = new ApprovalManager(bus);
        approvals.bindGrant(permission);

        // 快照钩子：家目录工作区自动关闭（防 git add -A 全盘扫描）。
        boolean homeDir = workDir.toAbsolutePath().equals(Path.of(System.getProperty("user.home")).toAbsolutePath());
        if (homeDir && !o.noSnapshot) System.err.println("[config] 工作区=家目录，快照已自动关闭（请在项目目录启动）");
        SnapshotHook snapshots = (o.noSnapshot || homeDir) ? SnapshotHook.noop() : new ShadowGit(workDir, dataDir);

        EngineConfig cfg = new EngineConfig(o.model, ModelLimits.of(o.model), workDir,
                o.thinking, o.plan, o.turns, CliDefaults.DEF_RUN_TIMEOUT_MS, false);
        dev.harnessj.context.SummaryCompactor.CompactionService compaction =
                new dev.harnessj.context.SummaryCompactor.Llm(llm, store, cfg.limit(), o.model);

        AgentEngine engine = new AgentEngine(llm, registry, store, permission, approvals, bus, cfg,
                snapshots, compaction);
        taskTool.bindRunner(engine); // 破 tools↔engine 环（AgentRunner 注入）。[JC 约束]

        new TerminalReporter(bus).attach();

        String sid = o.session != null ? o.session : deriveId(workDir);
        var existing = store.session(sid);
        if (existing.isEmpty()) {
            store.create(sid, workDir.toString(), o.model);
        }
        return new App(engine, store, bus, approvals, permission, registry, questions, snapshots,
                dataDir, () -> {
            if (store instanceof AutoCloseable ac) {
                try {
                    ac.close();
                } catch (Exception ignore) {
                }
            }
            McpLoader.shutdown();
        });
    }

    /**
     * auto：env 里有 key 走 openai 兼容（base url 可指智谱/DeepSeek），否则 mock。
     */
    private static String[] resolveProvider(Options o) {
        String p = o.provider;
        if (CliDefaults.DEF_PROVIDER.equals(p) && env("HARNESS_PROVIDER") != null) p = env("HARNESS_PROVIDER");
        if (CliDefaults.DEF_PROVIDER.equals(p)) {
            if (env("HARNESS_API_KEY") != null || env("OPENAI_API_KEY") != null || env("ZHIPU_API_KEY") != null
                    || env("DEEPSEEK_API_KEY") != null) {
                p = "openai";
            } else if (env("ANTHROPIC_API_KEY") != null) {
                p = "anthropic";
            } else {
                p = "mock";
            }
        }
        if ("mock".equals(p) || o.scriptedClient != null) {
            if (o.scriptedClient == null) {
                o.scriptedClient = demoScript();
            }
            if (env("HARNESS_MODEL") != null) o.model = env("HARNESS_MODEL");
            return new String[]{"mock", "n/a", "n/a"};
        }
        String base = "anthropic".equals(p) ? CliDefaults.DEF_BASE_URL_ANTHROPIC : CliDefaults.DEF_BASE_URL_OPENAI;
        String key = switch (p) {
            case "anthropic" -> first(env("HARNESS_API_KEY"), env("ANTHROPIC_API_KEY"));
            default ->
                    first(env("HARNESS_API_KEY"), env("OPENAI_API_KEY"), env("ZHIPU_API_KEY"), env("DEEPSEEK_API_KEY"));
        };
        if (CliDefaults.DEF_BASE_URL_OPENAI.equals(base) && env("ZHIPU_API_KEY") != null) {
            base = CliDefaults.DEF_BASE_URL_ZHIPU; // 智谱 OpenAI 兼容端点
        }
        if (env("HARNESS_BASE_URL") != null) base = env("HARNESS_BASE_URL");
        if (o.baseUrl != null) base = o.baseUrl;
        String model = first(o.modelSet ? o.model : null, env("HARNESS_MODEL"),
                "anthropic".equals(p) ? CliDefaults.DEF_MODEL_ANTHROPIC : CliDefaults.DEF_MODEL_OPENAI_COMPAT);
        if (model != null) o.model = model;
        if (key == null)
            throw new IllegalStateException("provider=" + p + " 但无 API key（HARNESS_API_KEY/OPENAI_API_KEY/ZHIPU_API_KEY/ANTHROPIC_API_KEY）");
        return new String[]{p, base, key};
    }

    /**
     * MockLlmClient 无网络 demo。
     */
    private static MockLlmClient demoScript() {
        return new MockLlmClient()
                .then(new dev.harnessj.schema.LlmEvent.ToolCallReady("c1", "bash",
                                "{\"command\":\"echo harness-j engine up\"}"),
                        new dev.harnessj.schema.LlmEvent.Finish(dev.harnessj.schema.Message.FINISH_TOOL_CALLS,
                                new dev.harnessj.schema.Message.Usage(120, 20, 0, 0, 0)))
                .then(new dev.harnessj.schema.LlmEvent.TextStart(),
                        new dev.harnessj.schema.LlmEvent.TextDelta("任务完成：已运行 echo。"),
                        new dev.harnessj.schema.LlmEvent.TextEnd(),
                        new dev.harnessj.schema.LlmEvent.Finish(dev.harnessj.schema.Message.FINISH_STOP,
                                new dev.harnessj.schema.Message.Usage(140, 15, 0, 0, 0)));
    }

    private static synchronized java.util.Map<String, String> fileVars() {
        if (fileVars == null) fileVars = loadConf();
        return fileVars;
    }

    /**
     * 查找顺序：$HARNESS_CONF → ./config/harness.conf → ../config/harness.conf。
     */
    private static java.util.Map<String, String> loadConf() {
        java.util.Map<String, String> m = new java.util.HashMap<>();
        java.util.List<Path> cands = new java.util.ArrayList<>();
        String c = System.getenv("HARNESS_CONF");
        Path dir = Path.of(System.getProperty("user.dir"));
        if (c != null && !c.isBlank()) cands.add(Path.of(c));
        cands.add(dir.resolve("config/harness.conf"));
        if (dir.getParent() != null) cands.add(dir.getParent().resolve("config/harness.conf"));
        for (Path f : cands) {
            if (!Files.isRegularFile(f)) continue;
            try {
                for (String line : Files.readAllLines(f)) {
                    String l = line.strip();
                    if (l.isEmpty() || l.startsWith("#")) continue;
                    int eq = l.indexOf('=');
                    if (eq <= 0) continue;
                    m.put(l.substring(0, eq).strip(),
                            l.substring(eq + 1).strip().replaceAll("^\"|\"$|'$", ""));
                }
                System.err.println("[config] 已加载 " + f);
                return m;
            } catch (Exception ignore) {
            }
        }
        return m;
    }

    /**
     * 供边缘层（serve 的语音入口等）读配置：环境变量优先，其次 config/harness.conf。
     */
    public static String conf(String key) {
        return env(key);
    }

    private static String env(String k) {
        String v = System.getenv(k);
        if (v != null && !v.isBlank()) return v;
        v = fileVars().get(k);
        return v == null || v.isBlank() ? null : v;
    }

    /**
     * Anthropic 提示缓存开关（tools + system 段尾打 cache_control）。默认开，HARNESS_PROMPT_CACHE=0 关。
     */
    private static boolean promptCacheOn() {
        String v = env("HARNESS_PROMPT_CACHE");
        return v == null || !"0".equals(v.strip());
    }

    private static String first(String... vs) {
        for (String v : vs) if (v != null) return v;
        return null;
    }

    private static String deriveId(Path workDir) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(workDir.toRealPath().toString().getBytes());
            StringBuilder sb = new StringBuilder(CliDefaults.DEF_CLI_SESSION_PREFIX);
            for (int i = 0; i < CliDefaults.DEF_CLI_SESSION_BYTES; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (Exception e) {
            return CliDefaults.DEF_CLI_SESSION_PREFIX + Math.abs(workDir.toString().hashCode());
        }
    }

    public record App(AgentEngine engine, SessionStore store, EventBus bus, ApprovalManager approvals,
                      PermissionEngine permission, ToolRegistry registry, QuestionManager questions,
                      SnapshotHook snapshots, Path dataDir, Runnable onClose) {
    }

    public static class Options {
        public String model = CliDefaults.DEF_MOCK_MODEL;
        public boolean modelSet;
        public Path dir;
        public String session;
        public boolean thinking;
        public boolean plan;
        public boolean yolo = true;
        public int turns = 0;
        public String provider = CliDefaults.DEF_PROVIDER;       // auto|mock|openai|anthropic
        public String baseUrl;
        public String apiKey;
        public boolean memoryOnly;              // --mem 用内存 store
        public boolean noSnapshot;
        public LlmClient scriptedClient;        // bench 注入
    }

    /**
     * 模型限额简表：真实应从 models.json 目录加载。[详细设计 §3.3]
     */
    static final class ModelLimits {
        static dev.harnessj.schema.ModelLimit of(String model) {
            String m = model == null ? "" : model.toLowerCase();
            if (m.startsWith("claude")) return new dev.harnessj.schema.ModelLimit(CliDefaults.DEF_LIMIT_CLAUDE_CONTEXT, 0, CliDefaults.DEF_LIMIT_CLAUDE_OUTPUT);
            if (m.startsWith("gpt-4.1") || m.startsWith("o3"))
                return new dev.harnessj.schema.ModelLimit(CliDefaults.DEF_LIMIT_GPT_CONTEXT, 0, CliDefaults.DEF_LIMIT_GPT_OUTPUT);
            if (m.startsWith("deepseek")) return new dev.harnessj.schema.ModelLimit(CliDefaults.DEF_LIMIT_DEEPSEEK_CONTEXT, 0, CliDefaults.DEF_LIMIT_DEEPSEEK_OUTPUT);
            return new dev.harnessj.schema.ModelLimit(CliDefaults.DEF_LIMIT_DEFAULT_CONTEXT, 0, CliDefaults.DEF_LIMIT_DEFAULT_OUTPUT);
        }
    }
}
