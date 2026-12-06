package dev.harnessj.cli;

import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import dev.harnessj.common.CliDefaults;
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

    /** 解析出的可装配信息：一条 provider+model 的完整绑定。 */
    public record Binding(String providerId, String modelId, String protocol, String baseUrl,
                          String apiKey, ModelLimit limit, String title) {

        /** 展示/引用形式 {@code provider/model}。 */
        public String ref() {
            return providerId + "/" + modelId;
        }

        public boolean anthropic() {
            return CliDefaults.PROTOCOL_ANTHROPIC.equals(protocol);
        }
    }

    private final Map<String, JsonNode> providers = new LinkedHashMap<>();
    private final String defaultRef;
    private final String smallRef;
    private ModelConfig(Map<String, JsonNode> providers, String defaultRef, String smallRef) {
        this.providers.putAll(providers);
        this.defaultRef = defaultRef;
        this.smallRef = smallRef;
    }

    /** 进程级单例：首次访问时读盘，之后复用（CLI/serve 共用一份配置）。 */
    public static ModelConfig get() {
        ModelConfig mc = cached;
        if (mc == null) {
            synchronized (ModelConfig.class) {
                if (cached == null) {
                    cached = load(files(Path.of(System.getProperty("user.dir")),
                                    Path.of(System.getProperty("user.home")), forced),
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
                System.err.println("[config] " + CliDefaults.DEF_CONFIG_CONTENT_ENV + " 解析失败: " + e.getMessage());
            }
        }
        expandPlaceholders(root);
        Map<String, JsonNode> providers = new LinkedHashMap<>();
        root.path("provider").fields().forEachRemaining(e -> providers.put(e.getKey(), e.getValue()));
        String def = text(root.path("model"));
        String small = text(root.path("small_model"));
        if (used.isEmpty() && !inlined && def == null && providers.isEmpty()) {
            System.err.println("[config] 未找到 " + CliDefaults.DEF_CONFIG_FILE
                    + "（可放 ~/.config/harness/ 或项目 config/ 或设 $" + CliDefaults.DEF_CONFIG_ENV + "）：退回环境变量/mock");
        } else if (!used.isEmpty()) {
            System.err.println("[config] 模型配置 " + String.join(" + ", used.stream().map(Path::toString).toList()));
        }
        return new ModelConfig(providers, def, small);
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

    private static Binding binding(JsonNode p, String pid, String mid) {
        JsonNode opts = p.path("options");
        String base = text(opts.path("baseURL"));
        if (base == null) base = text(opts.path("baseUrl"));
        String key = text(opts.path("apiKey"));
        if (key != null && key.isBlank()) key = null;
        String npm = text(p.path("npm"));
        JsonNode models = p.path("models").path(mid);
        JsonNode lim = models.path("limit");
        ModelLimit ml = new ModelLimit(lim.path("context").asInt(0), 0, lim.path("output").asInt(0));
        String title = text(models.path("name"));
        if (title == null) title = text(models.path("modelId"));
        return new Binding(pid, mid, protocol(p, npm, base), base, key, ml, title);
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
            System.err.println("[config] 解析失败 " + f + ": " + e.getMessage());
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
                    System.err.println("[config] {file:" + m.group(1) + "} 读取失败: " + e.getMessage());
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
