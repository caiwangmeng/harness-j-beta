package dev.harnessj.cli;

import dev.harnessj.common.CliDefaults;
import dev.harnessj.common.EngineDefaults;
import dev.harnessj.common.RepoPaths;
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
import dev.harnessj.observability.TimingCollector;
import dev.harnessj.permission.*;
import dev.harnessj.schema.ModelLimit;
import dev.harnessj.snapshot.ShadowGit;
import dev.harnessj.snapshot.SnapshotHook;
import dev.harnessj.store.InMemorySessionStore;
import dev.harnessj.store.SessionStore;
import dev.harnessj.store.SqliteSessionStore;
import dev.harnessj.tool.ToolRegistry;
import dev.harnessj.tool.Truncate;
import dev.harnessj.tool.builtin.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 纯手工装配（详细设计 §0 装配序列的完整版）：Provider(harness.json)→Retrying→CostTracker→
 * Store(SQLite/内存)→Registry(十件套工具)→Permission(grants 持久化)→Snapshot→Compaction→Engine。零框架。
 */
public final class Assemble {

    private static final dev.harnessj.log.Log log = dev.harnessj.log.Logs.get(Assemble.class);

    private static Map<String, String> fileVars;
    private static Map<String, String> jsonVars;

    private Assemble() {
    }

    public static App build(Options o) {
        if (o.config != null) ModelConfig.pointTo(o.config);
        EventBus bus = new EventBus();
        Path workDir = o.dir != null ? o.dir : defaultWorkDir();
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
        Resolved r = resolveModel(o);
        LlmClient provider = CliDefaults.PROTOCOL_ANTHROPIC.equals(r.protocol)
                ? new AnthropicClient(r.baseUrl, r.apiKey, promptCacheOn())
                : new OpenAICompatClient(r.baseUrl, r.apiKey);
        if (o.scriptedClient != null) provider = o.scriptedClient;
        LlmClient llm = new CostTracker(new RetryingLlmClient(provider, RetryPolicy.defaults()), store);

        // 4. Registry：四原语 + glob/grep（找文件/搜内容必须走有界检索，交给 bash find 会撞满 shell 超时）
        //    + todo/question/skill/task。[详细设计 §5.4]
        ToolRegistry registry = new ToolRegistry(new Truncate(dataDir));
        registry.register(new ReadTool());
        registry.register(new WriteTool());
        registry.register(new EditTool());
        registry.register(new GlobTool());
        registry.register(new GrepTool());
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
        // 提问等待必须 ≥ 人能读完 N 题选项并逐题作答的时间：旧值 120s 写死在 CliDefaults，
        // 多题场景一超时引擎就带着半截答案继续跑（表现为"没答完就开始"）。与审批同源可配。
        long questionTimeout = longConf("HARNESS_QUESTION_TIMEOUT_MS", EngineDefaults.DEF_QUESTION_TIMEOUT_MS);
        registry.register(new QuestionTool((id, sid, qs) -> questions.ask(dev.harnessj.ctx.Ctx.background(), id, sid, qs, questionTimeout)));
        registry.register(new ReadSkillTool());
        registry.register(new WebFetchTool());   // P0：网页抓取收口（替代 bash curl 试探）
        TaskTool taskTool = new TaskTool();
        registry.register(taskTool);
        // MCP 暂未接入：harness.json 的 mcp 段与 .harness/mcp.json 均被忽略（后续里程碑再开）。

        // 权限：内置默认集/yolo + harness.json permission 节（后者赢）+ 持久化 always 授权。
        RuleSet rules = o.yolo ? RuleSet.yolo() : RuleSet.defaults();
        int cfgRules = rules.applyPermission(permissionEntries(r.permission));
        if (cfgRules > 0) log.info("permission 节生效 {} 条覆盖规则（内置默认集之后追加）", cfgRules);
        DefaultPermissionEngine permission = new DefaultPermissionEngine(rules, store.loadGrants(), store::saveGrant);
        ApprovalManager approvals = new ApprovalManager(bus);
        approvals.bindGrant(permission);

        // 快照钩子：家目录工作区自动关闭（防 git add -A 全盘扫描）。
        boolean homeDir = workDir.toAbsolutePath().equals(Path.of(RepoPaths.home()).toAbsolutePath());
        if (homeDir && !o.noSnapshot) log.warn("工作区=家目录，快照已自动关闭（请在项目目录启动，避免 git add -A 全盘扫描）");
        // of() 而非 new：同一工作区复用同一实例（共享 init/index/熔断状态），不同工作区各自独立
        // —— 会话切目录后 forSession() 会取到对应目录的实例，快照范围与工具写入范围这才对得上。
        SnapshotHook snapshots = (o.noSnapshot || homeDir) ? SnapshotHook.noop() : ShadowGit.of(workDir, dataDir);

        ModelLimit limit = r.limit != null ? r.limit : ModelLimits.of(o.model);
        // 审批等待上限与「拒绝后是否继续跑」必须可配：
        // 旧代码这里硬塞 CliDefaults.DEF_RUN_TIMEOUT_MS(120s) 当 approvalTimeoutMs —— 语义串了，
        // 导致 EngineDefaults.DEF_APPROVAL_TIMEOUT_MS 改了根本不生效（实测两次审批超时都精确 120s）；
        // 而 continueLoopOnDeny 硬编码 false，一次没人点的审批 = 整轮作废（实测扔掉 33 / 53 轮）。
        long approvalTimeout = longConf("HARNESS_APPROVAL_TIMEOUT_MS", EngineDefaults.DEF_APPROVAL_TIMEOUT_MS);
        boolean continueOnDeny = boolConf("HARNESS_CONTINUE_ON_DENY", true);
        EngineConfig cfg = new EngineConfig(o.model, limit, workDir,
                o.thinking, o.plan, o.turns, approvalTimeout, continueOnDeny, r.compaction);
        // 摘要/压缩走 small_model（若配置了），预留量随 compaction.reserved 走。[OC small_model]
        String compModel = o.smallModel != null ? o.smallModel : o.model;
        ModelLimit compLimit = o.smallLimit != null ? o.smallLimit : limit;
        dev.harnessj.context.SummaryCompactor.CompactionService compaction =
                new dev.harnessj.context.SummaryCompactor.Llm(llm, store, compLimit, compModel,
                        r.compaction.reserved(compLimit), r.compaction.protectLastTurns(),
                        r.compaction.tailBudgetRatio(), r.compaction.tailCeilingRatio(),
                        r.compaction.tailBudgetTokens(), r.compaction.tailCeilingTokens());

        // 生效配置快照（每次装配一条 INFO）：层级 merge 后的最终值 + 每个字段的来源层 + 两个派生量，
        // 让「运行时到底按哪份配置在压缩」可被直接回答，而不是靠猜 harness.json 的覆盖顺序。
        log.info("effective config model={} protocol={} limit={} small={} snapshot={} yolo={} plan={} "
                        + "thinking={} maxTurns={} | compaction[{}] | sources={}",
                o.model, r.protocol, r.limit == null ? "unknown" : r.limit.context(), o.smallModel == null ? o.model : o.smallModel,
                homeDir || o.noSnapshot ? "off" : "shadow-git", o.yolo, o.plan, o.thinking, o.turns,
                cfg.compaction().describe(cfg.limit()),
                r.compactionSources);

        // 启动校验·阶段二：必须放在这里而不是更前面——Assemble 是「编译期常量 × harness.json 覆盖」
        // 的唯一合并点，只有 cfg.compaction() 拿到的是生效值；拿 ModelConfig.CompactionCfg 校验会漏掉
        // "显式配了非法值"这一类（其字段全装箱，null 只代表该层未声明）。校验不过则 exit 2。
        StartupGuards.checkConfigOrDie(cfg.compaction(), cfg.limit());

        AgentEngine engine = new AgentEngine(llm, registry, store, permission, approvals, bus, cfg,
                snapshots, compaction);
        taskTool.bindRunner(engine); // 破 tools↔engine 环（AgentRunner 注入）。[JC 约束]

        // 计时采集（横切，需求：页面要知道"这个 bash 跑了多久 / 这句话等了多久"）。
        // 必须先 use 再 attach：use 让 registry 的 execute 两侧给出真实执行区间，attach 让它拿到
        // run 边界与人工挂起。装配漏在这里之外（比如忘了 use）就是静默无计时，故下面打一条 INFO 自检。
        TimingCollector timings = new TimingCollector(bus, store);
        registry.use(timings);
        timings.attach();
        log.info("timing attached middleware={} tickAfterMs={}（页面耗时/心跳依赖此装配）",
                registry.middlewares().contains(timings), TimingCollector.DEF_TICK_AFTER_MS);

        new TerminalReporter(bus).attach();

        String sid = o.session != null ? o.session : deriveId(workDir);
        var existing = store.session(sid);
        if (existing.isEmpty()) {
            store.create(sid, workDir.toString(), o.model);
        }
        dev.harnessj.context.PromptComposer.reloadSkills(sid, workDir);
        return new App(engine, store, bus, approvals, permission, registry, questions, snapshots,
                dataDir, timings, () -> {
            timings.close();   // 定时器线程是 daemon，不关也不会挂住 JVM；显式关是为了退出时不再空转
            if (store instanceof AutoCloseable ac) {
                try {
                    ac.close();
                } catch (Exception ignore) {
                }
            }
        });
    }

    /**
     * 模型解析：优先 harness.json（opencode 全局 JSON 风格），否则环境变量/config/harness.conf 兜底。
     */
    private static Resolved resolveModel(Options o) {
        if (o.scriptedClient != null || CliDefaults.PROTOCOL_MOCK.equals(o.provider)) return mock(o);
        ModelConfig mc = ModelConfig.get();
        if (!mc.isEmpty() && (CliDefaults.DEF_PROVIDER.equals(o.provider) || mc.hasProvider(o.provider))) {
            ModelConfig.Binding b = pick(mc, o);
            if (b == null && o.modelSet) {
                throw new IllegalStateException("--model " + o.model + " 不在 " + CliDefaults.DEF_CONFIG_FILE
                        + " 中；可用: " + mc.refs());
            }
            if (b != null) {
                if (CliDefaults.PROTOCOL_MOCK.equals(b.protocol())) {
                    o.model = b.modelId();
                    if (o.scriptedClient == null) o.scriptedClient = demoScript();
                    // mock 也吃 permission/compaction/limit 三节（离线演示同样可验证配置）
                    log.debug("binding ref={} protocol=mock permission+={}", b.ref(), b.permission().size());
                    return new Resolved(CliDefaults.PROTOCOL_MOCK, "n/a", "n/a", b.modelId(),
                            b.limit().context() > 0 ? b.limit() : null,
                            toCompaction(b.compaction()), b.permission());
                }
                String base = first(b.baseUrl(), env("HARNESS_BASE_URL"));
                String key = first(b.apiKey(), envKey(b.protocol()));
                if (base == null)
                    throw new IllegalStateException("provider " + b.providerId() + " 缺 options.baseURL（" + CliDefaults.DEF_CONFIG_FILE + "）");
                if (key == null)
                    throw new IllegalStateException("provider " + b.providerId() + " 缺 apiKey（options.apiKey / {env:VAR} / "
                            + (b.anthropic() ? "HARNESS_API_KEY|ANTHROPIC_API_KEY" : "HARNESS_API_KEY|OPENAI_API_KEY") + "）");
                o.model = b.modelId();
                ModelLimit lim = b.limit().context() > 0 ? b.limit() : ModelLimits.of(b.modelId());
                ModelConfig.Binding s = mc.small();
                if (s != null && !s.ref().equals(b.ref())) {
                    o.smallModel = s.modelId();
                    o.smallLimit = s.limit().context() > 0 ? s.limit() : ModelLimits.of(s.modelId());
                }
                EngineConfig.Compaction cmp = toCompaction(b.compaction());
                log.debug("binding ref={} protocol={} ctx={} out={} small={} permission+={} compaction.auto={}",
                        b.ref(), b.protocol(), lim.context(), lim.output(), o.smallModel,
                        b.permission().size(), cmp.auto());
                if (!cmp.auto())
                    log.warn("compaction.auto=false：溢出不自动压缩，必要时用 /compact 手动触发");
                return new Resolved(b.protocol(), base, key, b.modelId(), lim, cmp, b.permission(),
                        b.compactionSources());
            }
        }
        return legacy(o);
    }

    /** 选哪条绑定：--provider &lt;id&gt; 指定 provider，--model 可为 provider/model 或裸 model，否则顶层 model。 */
    private static ModelConfig.Binding pick(ModelConfig mc, Options o) {
        String p = CliDefaults.DEF_PROVIDER.equals(o.provider) ? null : o.provider;
        String model = o.modelSet ? o.model : null;
        if (p != null && mc.hasProvider(p)) return mc.inProvider(p, first(model, mc.defaultRef()));
        if (model != null) return mc.resolve(model);
        ModelConfig.Binding b = mc.def();
        return b != null ? b : (p != null ? mc.inProvider(p, null) : null);
    }

    /** compaction 节 → 引擎配置（未声明的字段取内置默认）。 */
    private static EngineConfig.Compaction toCompaction(ModelConfig.CompactionCfg c) {
        if (c == null) return EngineConfig.Compaction.defaults();
        return new EngineConfig.Compaction(c.auto() == null || c.auto(),
                c.reserved() == null ? 0 : c.reserved(),
                // 未声明 → 0（不覆盖），让 prune 保护区走 usable×prune_protect_ratio；显式配置才用绝对值。
                c.preserveRecentTokens() == null ? 0 : c.preserveRecentTokens(),
                c.prune() == null || c.prune(),
                c.threshold() == null ? dev.harnessj.common.ContextDefaults.DEF_COMPACTION_THRESHOLD
                        : c.threshold(),
                c.protectLastTurns() == null ? dev.harnessj.common.ContextDefaults.DEF_COMPACTION_PROTECT_LAST_TURNS
                        : c.protectLastTurns(),
                c.tailBudgetRatio() == null ? dev.harnessj.common.ContextDefaults.DEF_TAIL_BUDGET_RATIO
                        : c.tailBudgetRatio(),
                c.tailCeilingRatio() == null ? dev.harnessj.common.ContextDefaults.DEF_TAIL_CEILING_RATIO
                        : c.tailCeilingRatio(),
                c.tailBudgetTokens() == null ? 0 : c.tailBudgetTokens(),
                c.tailCeilingTokens() == null ? 0 : c.tailCeilingTokens(),
                c.viewWatermarkRatio() == null ? dev.harnessj.common.ContextDefaults.DEF_VIEW_WATERMARK_RATIO
                        : c.viewWatermarkRatio(),
                c.viewProtectTurns() == null ? dev.harnessj.common.ContextDefaults.DEF_VIEW_PROTECT_TURNS
                        : c.viewProtectTurns(),
                c.pruneProtectRatio() == null ? dev.harnessj.common.ContextDefaults.DEF_PRUNE_PROTECT_RATIO
                        : c.pruneProtectRatio());
    }

    /** mock：无网络 demo（顶层 permission/compaction 节仍然生效）。 */
    private static Resolved mock(Options o) {
        if (o.scriptedClient == null) o.scriptedClient = demoScript();
        if (env("HARNESS_MODEL") != null) o.model = env("HARNESS_MODEL");
        ModelConfig mc = ModelConfig.get();
        return new Resolved(CliDefaults.PROTOCOL_MOCK, "n/a", "n/a", o.model, null,
                toCompaction(mc.compaction()), mc.permission());
    }

    /**
     * 兜底路径（无 harness.json 时）：auto → env 里有 key 走 openai 兼容（base url 可指智谱/DeepSeek），否则 mock。
     */
    private static Resolved legacy(Options o) {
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
        if ("mock".equals(p)) return mock(o);
        String base = "anthropic".equals(p) ? CliDefaults.DEF_BASE_URL_ANTHROPIC : CliDefaults.DEF_BASE_URL_OPENAI;
        String key = envKey(p);
        if (CliDefaults.DEF_BASE_URL_OPENAI.equals(base) && env("ZHIPU_API_KEY") != null) {
            base = CliDefaults.DEF_BASE_URL_ZHIPU; // 智谱 OpenAI 兼容端点
        }
        if (env("HARNESS_BASE_URL") != null) base = env("HARNESS_BASE_URL");
        if (o.baseUrl != null) base = o.baseUrl;
        String model = first(o.modelSet ? o.model : null, env("HARNESS_MODEL"),
                "anthropic".equals(p) ? CliDefaults.DEF_MODEL_ANTHROPIC : CliDefaults.DEF_MODEL_OPENAI_COMPAT);
        if (model != null) o.model = model;
        if (key == null)
            throw new IllegalStateException("provider=" + p + " 但无 API key（" + CliDefaults.DEF_CONFIG_FILE
                    + " 或 HARNESS_API_KEY/OPENAI_API_KEY/ZHIPU_API_KEY/ANTHROPIC_API_KEY）");
        return new Resolved(p, base, key, o.model, null,
                toCompaction(ModelConfig.get().compaction()), ModelConfig.get().permission());
    }

    private static String envKey(String protocol) {
        return CliDefaults.PROTOCOL_ANTHROPIC.equals(protocol)
                ? first(env("HARNESS_API_KEY"), env("ANTHROPIC_API_KEY"))
                : first(env("HARNESS_API_KEY"), env("OPENAI_API_KEY"), env("ZHIPU_API_KEY"), env("DEEPSEEK_API_KEY"));
    }

    /**
     * 一次模型解析结果：协议 + 端点 + 密钥 + 真实模型名 + 限额 + 压缩策略 + 权限覆盖。
     * 限额为 null 时按名字兜底；无 harness.json 时压缩/权限走内置默认。
     */
    private static final class Resolved {
        final String protocol;
        final String baseUrl;
        final String apiKey;
        final String model;
        final ModelLimit limit;
        final EngineConfig.Compaction compaction;
        final List<ModelConfig.PermissionRule> permission;
        /** compaction 各字段的来源层（观测用；无 harness.json 时为「内置默认」）。 */
        final String compactionSources;

        Resolved(String protocol, String baseUrl, String apiKey, String model, ModelLimit limit,
                 EngineConfig.Compaction compaction, List<ModelConfig.PermissionRule> permission) {
            this(protocol, baseUrl, apiKey, model, limit, compaction, permission, "内置默认");
        }

        Resolved(String protocol, String baseUrl, String apiKey, String model, ModelLimit limit,
                 EngineConfig.Compaction compaction, List<ModelConfig.PermissionRule> permission,
                 String compactionSources) {
            this.protocol = protocol;
            this.baseUrl = baseUrl;
            this.apiKey = apiKey;
            this.model = model;
            this.limit = limit;
            this.compaction = compaction != null ? compaction : EngineConfig.Compaction.defaults();
            this.permission = permission != null ? permission : List.of();
            this.compactionSources = compactionSources != null ? compactionSources : "内置默认";
        }
    }

    /** permission 节转 RuleSet.applyPermission 需要的三元组。 */
    private static List<String[]> permissionEntries(List<ModelConfig.PermissionRule> rules) {
        List<String[]> out = new ArrayList<>(rules.size());
        for (ModelConfig.PermissionRule r : rules) out.add(new String[]{r.tool(), r.pattern(), r.action()});
        return out;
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

    private static synchronized Map<String, String> fileVars() {
        if (fileVars == null) fileVars = loadConf();
        return fileVars;
    }

    /**
     * 非模型项（JAVA_HOME/ASR/PROMPT_CACHE）仍走 conf：查找顺序
     * $HARNESS_CONF → ./config/harness.conf → ../config/harness.conf。模型项见 {@link ModelConfig}。
     */
    private static java.util.Map<String, String> loadConf() {
        Map<String, String> m = new java.util.HashMap<>();
        List<Path> cands = new java.util.ArrayList<>();
        String c = System.getenv("HARNESS_CONF");
        Path dir = defaultWorkDir();   // 不用 user.dir：pwd 漂移会让 conf 静默读不到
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
                            // 展开 ~/$HOME/$HARNESS_REPO_ROOT：conf 是 shell 语法，脚本 source 时会自动展开，
                            // 而这里逐行自解析不会 —— 不补这一步，IDE/裸 java -jar 起进程时
                            // conf 里写的 "~/x" 就是个字面量路径（换机器/换账号必挂）。
                            RepoPaths.expandVars(l.substring(eq + 1).strip().replaceAll("^\"|\"$|'$", "")));
                }
                log.info("已加载 legacy 配置 {}", f);
                return m;
            } catch (Exception ignore) {
            }
        }
        return m;
    }

    /**
     * 供边缘层（serve 的语音入口等）读配置：环境变量优先，其次 config/harness.conf，最后 harness.json 派生值。
     */
    public static String conf(String key) {
        return env(key);
    }

    private static String env(String k) {
        String v = System.getenv(k);
        if (v != null && !v.isBlank()) return v;
        v = fileVars().get(k);
        if (v == null || v.isBlank()) v = jsonVars().get(k);
        return v == null || v.isBlank() ? null : v;
    }

    /** 数值型配置（env → harness.conf → harness.json 同名 key），非法/缺失回落默认值。 */
    private static long longConf(String key, long def) {
        String v = env(key);
        if (v == null) return def;
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException bad) {
            log.warn("配置 {}={} 不是合法数字，回落默认 {}", key, v, def);
            return def;
        }
    }

    /** 布尔型配置：1/true/yes/on 为真，其余显式值视为假；缺失回落默认值。 */
    private static boolean boolConf(String key, boolean def) {
        String v = env(key);
        if (v == null) return def;
        String s = v.trim().toLowerCase();
        if (s.isEmpty()) return def;
        return "1".equals(s) || "true".equals(s) || "yes".equals(s) || "on".equals(s);
    }

    /** harness.json 的默认模型绑定翻译成 HARNESS_* 语义，供 ASR 等沿用旧读取方式。 */
    private static synchronized Map<String, String> jsonVars() {
        if (jsonVars == null) {
            Map<String, String> m = new java.util.HashMap<>();
            ModelConfig.Binding b = ModelConfig.get().def();
            if (b != null) {
                if (b.baseUrl() != null) m.put("HARNESS_BASE_URL", b.baseUrl());
                if (b.apiKey() != null) m.put("HARNESS_API_KEY", b.apiKey());
                m.put("HARNESS_MODEL", b.modelId());
                m.put("HARNESS_PROVIDER", b.protocol());
            }
            jsonVars = m;
        }
        return jsonVars;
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

    /**
     * 装配级工作区缺省值：{@code HARNESS_WORK_DIR}（别名 {@code HARNESS_WORKSPACE}）→ 否则 user.dir。
     * <p>刻意不只用 user.dir：serve 常驻，而 user.dir 取决于「谁在哪个目录敲了这条命令」，
     * 在家目录误启动一次就会让之后所有新建会话落在 ~（实测踩过）。启动器现在总会导出该变量。
     */
    public static Path defaultWorkDir() {
        String v = System.getenv(CliDefaults.DEF_WORK_DIR_ENV);
        if (v == null || v.isBlank()) v = System.getenv(CliDefaults.DEF_WORKSPACE_ENV);
        if (v == null || v.isBlank()) return Path.of(System.getProperty("user.dir"));
        return Path.of(RepoPaths.expandHome(v)).toAbsolutePath().normalize();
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

    /**
     * 装配产物。
     *
     * <p>{@code timings} 是计时采集器（页面读"这条命令跑了多久 / 这句话等了多久"靠它）。
     * 刻意声明成可空而不是必填非 null：serve 之外还有 eval/bench 之类只跑引擎、不开 Web 的入口，
     * 计时属可选观测，缺了页面退回本地走秒即可，绝不该因为观测件缺失而让引擎起不来。
     * 但<b>不要在 App 上开一个不传 timings 的便捷构造</b>——实测那样会让装配点漏传参数时
     * 静默编译通过、页面一直拿不到计时（正是这次踩的坑）。要空就显式传 null。
     */
    public record App(AgentEngine engine, SessionStore store, EventBus bus, ApprovalManager approvals,
                      PermissionEngine permission, ToolRegistry registry, QuestionManager questions,
                      SnapshotHook snapshots, Path dataDir, TimingCollector timings, Runnable onClose) {
    }

    public static class Options {
        public String model = CliDefaults.DEF_MOCK_MODEL;
        public boolean modelSet;
        public String smallModel;               // small_model 的模型 id（摘要/压缩）
        public ModelLimit smallLimit;
        public Path dir;
        public String session;
        public boolean thinking;
        public boolean plan;
        public boolean yolo = true;
        public int turns = 0;
        public String provider = CliDefaults.DEF_PROVIDER;       // auto|mock|openai|anthropic|<harness.json 里的 provider id>
        public String config;                                    // --config 指定 harness.json
        public String baseUrl;
        public String apiKey;
        public boolean memoryOnly;              // --mem 用内存 store
        public boolean noSnapshot;
        public LlmClient scriptedClient;        // bench 注入
    }

    /**
     * 模型限额兜底表：harness.json 里该模型未声明 limit 时按名字猜。[详细设计 §3.3]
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
