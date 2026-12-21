package dev.harnessj.cli;

import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import dev.harnessj.common.CliDefaults;
import dev.harnessj.common.RepoPaths;
import dev.harnessj.schema.ModelLimit;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * opencode 全局 JSON 风格的模型配置：{@code provider/<id>/{npm,options.baseURL,options.apiKey,models/<id>/limit}}
 * + 顶层 {@code model} / {@code small_model}。[OC config/config.ts]
 *
 * <p>合并链（存在即读，后者深覆盖前者）[详细设计 §9]：
 * {@code ~/.config/harness/config.json} → {@code ~/.config/harness/harness.json} → {@code $HARNESS_CONFIG}
 * → 自 cwd 向上到 git root 的每级 {@code harness.json|harness.jsonc|.harness/harness.json|config/harness.json}
 * → {@code $HARNESS_CONFIG_CONTENT}（内联 JSON，最高优先级）。
 *
 * <p>字符串里的 {@code {env:VAR}} / {@code {file:path}} 占位先展开，密钥可只留在 env 或独立文件里。
 * {@code mcp}/{@code permission}/{@code compaction}/{@code agents} 等段本版本不支持，解析时忽略。
 */
public final class ModelConfig {

    private static final dev.harnessj.log.Log log = dev.harnessj.log.Logs.get(ModelConfig.class);

    private static final Pattern ENV_REF = Pattern.compile("\\{env:([A-Za-z_][A-Za-z0-9_]*)}");
    private static final Pattern FILE_REF = Pattern.compile("\\{file:([^}]+)}");
    private static final ObjectMapper MAPPER = JsonMapper.builder()
            .enable(JsonReadFeature.ALLOW_JAVA_COMMENTS)   // 允许 // 注释与尾逗号：配置写起来更像 jsonc
            .enable(JsonReadFeature.ALLOW_TRAILING_COMMA)
            .build();
    private static volatile ModelConfig cached;
    private static volatile String forced;

    /** 显式指定配置文件（{@code --config}）：排他单文件，不再合并其它层级；传 null 回到默认查找链。 */
    public static synchronized void pointTo(String path) {
        forced = path == null || path.isBlank() ? null : path;
        cached = null;
    }

    /** permission 节展开后的一条规则（顺序即优先级，后者赢，同 RuleSet findLast）。 */
    public record PermissionRule(String tool, String pattern, String action) {
    }

    /**
     * compaction 节合并结果；字段为 null 表示该层未声明，由装配层取内置默认。
     *
     * @param sources 每个字段最终由哪一层决定（{@code threshold=model,prune=provider,…}），
     *                观测必须能回答「运行时到底取的是哪份配置」——只看最终值看不出层级覆盖。
     */
    public record CompactionCfg(Boolean auto, Integer reserved, Integer preserveRecentTokens, Boolean prune,
                                Double threshold, Integer protectLastTurns, Double tailBudgetRatio,
                                Double tailCeilingRatio, Integer tailBudgetTokens, Integer tailCeilingTokens,
                                Double viewWatermarkRatio, Integer viewProtectTurns, Double pruneProtectRatio,
                                Map<String, String> sources) {

        /** 声明层的来源串；未声明的字段列在 {@code =default} 里。 */
        public String describeSources() {
            if (sources == null || sources.isEmpty()) return "全部内置默认";
            return sources.toString();
        }
    }

    /** 解析出的可装配信息：一条 provider+model 的完整绑定（含该模型的 permission/compaction 生效值）。 */
    public record Binding(String providerId, String modelId, String protocol, String baseUrl,
                          String apiKey, ModelLimit limit, String title,
                          List<PermissionRule> permission, CompactionCfg compaction) {

        /** 展示/引用形式 {@code provider/model}。 */
        public String ref() {
            return providerId + "/" + modelId;
        }

        public boolean anthropic() {
            return CliDefaults.PROTOCOL_ANTHROPIC.equals(protocol);
        }

        /** compaction 各字段的最终来源层（观测用）。 */
        public String compactionSources() {
            return compaction == null ? "默认" : compaction.describeSources();
        }
    }

    private final Map<String, JsonNode> providers = new LinkedHashMap<>();
    private final JsonNode root;
    private final String defaultRef;
    private final String smallRef;

    private ModelConfig(Map<String, JsonNode> providers, JsonNode root, String defaultRef, String smallRef) {
        this.providers.putAll(providers);
        this.root = root;
        this.defaultRef = defaultRef;
        this.smallRef = smallRef;
    }

    /** 顶层 {@code permission} 节（无绑定时的全局视角）。 */
    public List<PermissionRule> permission() {
        return permissionRules(root.path("permission"));
    }

    /** 顶层 {@code compaction} 节。 */
    public CompactionCfg compaction() {
        return compactionCfg(new String[]{"config"}, root.path("compaction"));
    }

    /** 进程级单例：首次访问时读盘，之后复用（CLI/serve 共用一份配置）。 */
    public static ModelConfig get() {
        ModelConfig mc = cached;
        if (mc == null) {
            synchronized (ModelConfig.class) {
                if (cached == null) {
                    // 首个搜索根用装配级工作区（HARNESS_WORK_DIR → 否则 user.dir），不能只信 user.dir：
                    // pwd 漂到家目录时 config/harness.json 会静默读不到，表现为"密钥/模型突然失效"。
                    // 注：这里取环境变量而不是 -d 参数——ModelConfig 可能在 Assemble 拿到 dir 之前就被
                    // 访问，run -d <dir> 的配置搜索根仍按 env/cwd 走（与改动前一致，非回归）。
                    cached = load(files(Assemble.defaultWorkDir(),
                                    Path.of(RepoPaths.home()), forced),
                            System.getenv(CliDefaults.DEF_CONFIG_CONTENT_ENV));
                }
                mc = cached;
            }
        }
        return mc;
    }

    /** 从指定文件（可多个，后者覆盖前者）装配，供测试与显式指定用。 */
    public static ModelConfig load(List<Path> paths) {
        return load(paths, null);
    }

    /** paths 依次深合并，最后叠加 inline（$HARNESS_CONFIG_CONTENT 语义）。 */
    public static ModelConfig load(List<Path> paths, String inline) {
        ObjectNode root = MAPPER.createObjectNode();
        List<Path> used = new ArrayList<>();
        for (Path f : paths) {
            JsonNode n = read(f);
            if (n == null) continue;
            merge(root, n);
            used.add(f);
        }
        boolean inlined = false;
        if (inline != null && !inline.isBlank()) {
            try {
                JsonNode n = MAPPER.readTree(expandPlaceholders(inline));
                if (n != null && n.isObject()) {
                    merge(root, n);
                    inlined = true;
                }
            } catch (Exception e) {
                log.warn("环境变量 {} 的 inline JSON 解析失败（忽略该层）: {}", CliDefaults.DEF_CONFIG_CONTENT_ENV, e.toString());
            }
        }
        expandPlaceholders(root);
        Map<String, JsonNode> providers = new LinkedHashMap<>();
        root.path("provider").fields().forEachRemaining(e -> providers.put(e.getKey(), e.getValue()));
        String def = text(root.path("model"));
        String small = text(root.path("small_model"));
        if (used.isEmpty() && !inlined && def == null && providers.isEmpty()) {
            log.warn("未找到 {}（可放 ~/{} 或项目 config/ 或设 ${}）：退回环境变量/mock",
                    CliDefaults.DEF_CONFIG_FILE, CliDefaults.DEF_GLOBAL_CONFIG_DIR, CliDefaults.DEF_CONFIG_ENV);
        } else if (!used.isEmpty()) {
            log.info("模型配置层级（后者覆盖前者）: {}", String.join(" ← ", used.stream().map(Path::toString).toList()));
        }
        return new ModelConfig(providers, root, def, small);
    }

    /** 无任何配置（走环境变量/mock 老路径）。 */
    public boolean isEmpty() {
        return providers.isEmpty() && defaultRef == null;
    }

    public boolean hasProvider(String id) {
        return id != null && providers.containsKey(id);
    }

    public boolean hasModel(String ref) {
        return resolve(ref) != null;
    }

    /** 全部可用引用 {@code provider/model}（配置报错时提示用）。 */
    public List<String> refs() {
        List<String> out = new ArrayList<>();
        providers.forEach((pid, p) -> p.path("models").fieldNames().forEachRemaining(mid -> out.add(pid + "/" + mid)));
        return out;
    }

    public String defaultRef() {
        return defaultRef;
    }

    /** 顶层 {@code model}。 */
    public Binding def() {
        return resolve(defaultRef);
    }

    /** 顶层 {@code small_model}（压缩/摘要等轻活用），未配置返回 null。 */
    public Binding small() {
        return smallRef == null ? null : resolve(smallRef);
    }

    /**
     * 解析引用：{@code provider/model} 精确匹配；裸 {@code model} 在各 provider 的 models 里找；
     * {@code provider} 单段则取该 provider 的首个模型。找不到返回 null（交调用方兜底）。
     */
    public Binding resolve(String ref) {
        if (ref == null || ref.isBlank()) return null;
        String r = ref.strip();
        int slash = r.indexOf('/');
        if (slash > 0) {
            JsonNode p = providers.get(r.substring(0, slash));
            return p == null ? null : binding(p, r.substring(0, slash), r.substring(slash + 1));
        }
        for (Map.Entry<String, JsonNode> e : providers.entrySet()) {
            if (e.getValue().path("models").has(r)) return binding(e.getValue(), e.getKey(), r);
            if (e.getKey().equals(r)) {
                String first = firstModelId(e.getValue());
                return first == null ? null : binding(e.getValue(), e.getKey(), first);
            }
        }
        return null;
    }

    /** 指定 provider 下的模型（model 可为 null 或 {@code provider/model}，取该 provider 首个模型兜底）。 */
    public Binding inProvider(String providerId, String model) {
        JsonNode p = providers.get(providerId);
        if (p == null) return null;
        String mid = model == null ? null : (model.startsWith(providerId + "/") ? model.substring(providerId.length() + 1) : model);
        if (mid == null) mid = firstModelId(p);
        if (mid == null) return null;
        return binding(p, providerId, mid);
    }

    // ---- 内部 ----

    private Binding binding(JsonNode p, String pid, String mid) {
        JsonNode opts = p.path("options");
        String base = text(opts.path("baseURL"));
        if (base == null) base = text(opts.path("baseUrl"));
        String key = text(opts.path("apiKey"));
        if (key != null && key.isBlank()) key = null;
        String npm = text(p.path("npm"));
        JsonNode models = p.path("models").path(mid);
        JsonNode lim = models.path("limit");
        int ctx = lim.path("context").asInt(0);
        int in = lim.path("input").asInt(0);
        int out = lim.path("output").asInt(0);
        // limit 合法性校验（CTX-04）：声明失真时 WARN，生效值仍按 min/原值，不静默。
        if (ctx > 0 && in > ctx) log.warn("model {}/{} limit.input={} > context={}，生效按 min(input,context) 取小", pid, mid, in, ctx);
        if (ctx > 0 && out >= ctx) log.warn("model {}/{} limit.output={} >= context={}，窗口声明可能失真（建议复核）", pid, mid, out, ctx);
        ModelLimit ml = new ModelLimit(ctx, in, out);
        String title = text(models.path("name"));
        if (title == null) title = text(models.path("modelId"));
        JsonNode model = p.path("models").path(mid);
        return new Binding(pid, mid, protocol(p, npm, base), base, key, ml, title,
                // 层级：顶层 < provider < model（后者追加在后，findLast 自然赢）
                merged(root.path("permission"), p.path("permission"), model.path("permission")),
                compactionCfg(new String[]{"config", "provider:" + pid, "model:" + mid},
                        root.path("compaction"), p.path("compaction"), model.path("compaction")));
    }

    /** 多层 permission 节展开成有序规则表（后层排在后面＝优先级更高）。 */
    private static List<PermissionRule> merged(JsonNode... layers) {
        List<PermissionRule> out = new ArrayList<>();
        for (JsonNode n : layers) out.addAll(permissionRules(n));
        return out;
    }

    /**
     * 单节 permission：{@code "allow"} | {@code {"bash":"ask"}} |
     * {@code {"bash":{"rm *":"ask","git *":"allow"}}} | 以上组成的数组。
     */
    private static List<PermissionRule> permissionRules(JsonNode n) {
        List<PermissionRule> out = new ArrayList<>();
        if (n == null || n.isMissingNode() || n.isNull()) return out;
        if (n.isArray()) {
            for (JsonNode it : n) out.addAll(fromOne(it));
            return out;
        }
        return fromOne(n);
    }

    private static List<PermissionRule> fromOne(JsonNode n) {
        List<PermissionRule> out = new ArrayList<>();
        if (n.isTextual()) {
            out.add(new PermissionRule("*", "*", action(n.asText())));
            return out;
        }
        if (!n.isObject()) return out;
        Iterator<Map.Entry<String, JsonNode>> tools = n.fields();
        while (tools.hasNext()) {
            Map.Entry<String, JsonNode> e = tools.next();
            String tool = toolAlias(e.getKey());
            JsonNode v = e.getValue();
            if (v.isTextual()) out.add(new PermissionRule(tool, "*", action(v.asText())));
            else if (v.isObject()) {
                Iterator<Map.Entry<String, JsonNode>> ps = v.fields();
                while (ps.hasNext()) {
                    Map.Entry<String, JsonNode> r = ps.next();
                    out.add(new PermissionRule(tool, r.getKey(), action(r.getValue().asText("ask"))));
                }
            }
        }
        return out;
    }

    private static String action(String s) {
        return s == null ? "ask" : s.strip().toLowerCase();
    }

    /** 工具名归一到 permissionKey：write/write_file 与 edit/edit_file 同组，webfetch→web_fetch。 */
    private static String toolAlias(String tool) {
        return switch (tool.strip().toLowerCase()) {
            case "webfetch", "web", "fetch" -> "web_fetch";
            case "write", "write_file" -> "edit";
            case "read_file" -> "read";
            case "edit_file" -> "edit";
            case "todo", "todowrite" -> "todowrite";
            case "skill", "read_skill" -> "read_skill";
            default -> tool.strip().toLowerCase();
        };
    }

    /** 多层 compaction 节合并：后层的显式字段覆盖前层，并记录最终来源层。 */
    private static CompactionCfg compactionCfg(String[] labels, JsonNode... layers) {
        Map<String, String> src = new LinkedHashMap<>();
        Boolean auto = null, prune = null;
        Integer reserved = null, preserve = null, protectLastTurns = null;
        Integer budgetTokens = null, ceilingTokens = null;
        Double threshold = null, budgetRatio = null, ceilingRatio = null;
        Integer viewProtectTurns = null;
        Double viewWatermarkRatio = null;
        Double pruneProtectRatio = null;
        for (int li = 0; li < layers.length; li++) {
            JsonNode n = layers[li];
            String tag = labels != null && li < labels.length ? labels[li] : "layer" + li;
            if (n == null || !n.isObject()) continue;
            if (n.hasNonNull("auto")) {
                auto = n.get("auto").asBoolean();
                src.put("auto", tag);
            }
            if (n.hasNonNull("prune")) {
                prune = n.get("prune").asBoolean();
                src.put("prune", tag);
            }
            if (n.hasNonNull("reserved")) {
                reserved = n.get("reserved").asInt();
                src.put("reserved", tag);
            }
            if (n.hasNonNull("threshold")) {
                threshold = n.get("threshold").asDouble();
                src.put("threshold", tag);
            }
            // 尾部保护：语义为「轮」，兼容旧 protect_last_n 键名（同样按轮解释）。
            Integer turns = intField(n, "protect_last_turns", "protectLastTurns", "protect_last_n", "protectLastN");
            if (turns != null) {
                protectLastTurns = turns;
                src.put("protect_last_turns", tag);
            }
            Double br = doubleField(n, "tail_budget_ratio", "tailBudgetRatio");
            if (br != null) {
                budgetRatio = br;
                src.put("tail_budget_ratio", tag);
            }
            Double cr = doubleField(n, "tail_ceiling_ratio", "tailCeilingRatio");
            if (cr != null) {
                ceilingRatio = cr;
                src.put("tail_ceiling_ratio", tag);
            }
            Integer bt = intField(n, "tail_budget_tokens", "tailBudgetTokens");
            if (bt != null) {
                budgetTokens = bt;
                src.put("tail_budget_tokens", tag);
            }
            Integer ct = intField(n, "tail_ceiling_tokens", "tailCeilingTokens");
            if (ct != null) {
                ceilingTokens = ct;
                src.put("tail_ceiling_tokens", tag);
            }
            Double vw = doubleField(n, "view_watermark_ratio", "viewWatermarkRatio");
            if (vw != null) {
                viewWatermarkRatio = vw;
                src.put("view_watermark_ratio", tag);
            }
            Integer vp = intField(n, "view_protect_turns", "viewProtectTurns");
            if (vp != null) {
                viewProtectTurns = vp;
                src.put("view_protect_turns", tag);
            }
            Double pr = doubleField(n, "prune_protect_ratio", "pruneProtectRatio");
            if (pr != null) {
                pruneProtectRatio = pr;
                src.put("prune_protect_ratio", tag);
            }
            JsonNode p = n.hasNonNull("preserve_recent_tokens") ? n.get("preserve_recent_tokens")
                    : n.get("preserveRecentTokens");
            if (p == null) p = n.get("preserve_recent");
            if (p != null && p.isNumber()) {
                preserve = p.asInt();
                src.put("preserve_recent_tokens", tag);
            }
        }
        return new CompactionCfg(auto, reserved, preserve, prune, threshold, protectLastTurns,
                budgetRatio, ceilingRatio, budgetTokens, ceilingTokens, viewWatermarkRatio, viewProtectTurns,
                pruneProtectRatio, src);
    }

    /** 依次取第一个存在的数字字段（snake_case / camelCase 别名共用），全无则 null。 */
    private static Integer intField(JsonNode n, String... keys) {
        for (String k : keys) {
            JsonNode v = n.get(k);
            if (v != null && v.isNumber()) return v.asInt();
        }
        return null;
    }

    /** 同上，取 double（用于比例口径字段）。 */
    private static Double doubleField(JsonNode n, String... keys) {
        for (String k : keys) {
            JsonNode v = n.get(k);
            if (v != null && v.isNumber()) return v.asDouble();
        }
        return null;
    }

    /** 协议判定：显式 {@code protocol} > {@code npm} > baseURL 特征 > openai 兼容。 */
    private static String protocol(JsonNode p, String npm, String base) {
        String explicit = text(p.path("protocol"));
        if (explicit != null) return normalize(explicit);
        if (npm != null) {
            String n = npm.toLowerCase();
            if (n.contains(CliDefaults.DEF_ANTHROPIC_URL_HINT)) return CliDefaults.PROTOCOL_ANTHROPIC;
            if (n.contains("openai") || n.contains("deepseek") || n.contains("zhipu") || n.contains("glm")
                    || n.contains("xai") || n.contains("groq") || n.contains("mistral") || n.contains("ollama")) {
                return CliDefaults.PROTOCOL_OPENAI;
            }
        }
        if (base != null && base.toLowerCase().contains(CliDefaults.DEF_ANTHROPIC_URL_HINT)) {
            return CliDefaults.PROTOCOL_ANTHROPIC;
        }
        return CliDefaults.PROTOCOL_OPENAI;
    }

    private static String normalize(String s) {
        String v = s.strip().toLowerCase();
        if (v.startsWith("anthropic")) return CliDefaults.PROTOCOL_ANTHROPIC;
        if (v.equals(CliDefaults.PROTOCOL_MOCK)) return CliDefaults.PROTOCOL_MOCK;
        return CliDefaults.PROTOCOL_OPENAI;
    }

    private static String firstModelId(JsonNode p) {
        Iterator<String> it = p.path("models").fieldNames();
        return it.hasNext() ? it.next() : null;
    }

    /** 配置链：pointed（$HARNESS_CONFIG / --config）为排他单文件；否则全局 + 项目 findUp 到 git root。 */
    static List<Path> files(Path cwd, Path home, String pointed) {
        List<Path> out = new ArrayList<>();
        if (pointed != null && !pointed.isBlank()) {
            out.add(Path.of(expandPlaceholders(pointed)));
            return out;
        }
        out.add(home.resolve(".config/harness/config.json"));          // 迁移前旧路径（兼容兜底）
        out.add(home.resolve(CliDefaults.DEF_GLOBAL_CONFIG_LEGACY));   // 迁移前旧路径（兼容兜底）
        out.add(home.resolve(CliDefaults.DEF_GLOBAL_CONFIG_ALT));
        out.add(home.resolve(CliDefaults.DEF_GLOBAL_CONFIG));
        List<Path> project = new ArrayList<>();
        for (Path d = cwd; d != null && !d.equals(d.getRoot()); ) {
            project.add(d.resolve(CliDefaults.DEF_CONFIG_FILE));
            project.add(d.resolve(CliDefaults.DEF_CONFIG_FILE_ALT));
            project.add(d.resolve(CliDefaults.DEF_CONFIG_DIR).resolve(CliDefaults.DEF_CONFIG_FILE));
            project.add(d.resolve(CliDefaults.DEF_PROJECT_CONFIG_DIR).resolve(CliDefaults.DEF_CONFIG_FILE));
            if (Files.isDirectory(d.resolve(".git"))) break;   // git root 为止（无 git 则走到文件系统顶）
            d = d.getParent();
        }
        Collections.reverse(project);                          // 越靠近 cwd 越晚读＝覆盖优先
        out.addAll(project);
        return out;
    }

    private static JsonNode read(Path f) {
        if (f == null || !Files.isRegularFile(f)) return null;
        try {
            JsonNode n = MAPPER.readTree(Files.readString(f));
            return n != null && n.isObject() ? n : null;
        } catch (Exception e) {
            log.warn("配置解析失败，跳过该层 file={} err={}", f, e.toString());
            return null;
        }
    }

    /** 对象递归合并：同为对象则递归，否则覆盖。 */
    private static void merge(ObjectNode base, JsonNode over) {
        Iterator<Map.Entry<String, JsonNode>> it = over.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> e = it.next();
            if ("$schema".equals(e.getKey())) continue;
            JsonNode cur = base.get(e.getKey());
            if (cur instanceof ObjectNode co && e.getValue().isObject()) merge(co, e.getValue());
            else base.set(e.getKey(), e.getValue().deepCopy());
        }
    }

    /** 就地把字符串节点里的 {env:VAR}/{file:path} 占位展开。 */
    private static void expandPlaceholders(JsonNode node) {
        if (node instanceof ObjectNode obj) {
            List<String> names = new ArrayList<>();
            obj.fieldNames().forEachRemaining(names::add);
            for (String f : names) {
                JsonNode v = obj.get(f);
                if (v.isTextual()) obj.set(f, new TextNode(expandPlaceholders(v.asText())));
                else expandPlaceholders(v);
            }
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                JsonNode v = node.get(i);
                if (v.isTextual()) ((com.fasterxml.jackson.databind.node.ArrayNode) node).set(i, new TextNode(expandPlaceholders(v.asText())));
                else expandPlaceholders(v);
            }
        }
    }

    private static String expandPlaceholders(String s) {
        if (s == null) return null;
        if (s.contains("{env:")) {
            Matcher m = ENV_REF.matcher(s);
            StringBuilder sb = new StringBuilder();
            while (m.find()) m.appendReplacement(sb, Matcher.quoteReplacement(nz(System.getenv(m.group(1)))));
            m.appendTail(sb);
            s = sb.toString();
        }
        if (s.contains("{file:")) {
            Matcher m = FILE_REF.matcher(s);
            StringBuilder sb = new StringBuilder();
            while (m.find()) {
                String v;
                try {
                    v = Files.readString(Path.of(m.group(1).strip())).strip();
                } catch (Exception e) {
                    log.warn("{file:...} 占位读取失败 path={} err={}", m.group(1), e.toString());
                    v = m.group(0);
                }
                m.appendReplacement(sb, Matcher.quoteReplacement(v));
            }
            m.appendTail(sb);
            s = sb.toString();
        }
        return s;
    }

    private static String nz(String v) {
        return v == null ? "" : v;
    }

    private static String text(JsonNode n) {
        return n == null || !n.isTextual() ? null : n.asText();
    }
}
