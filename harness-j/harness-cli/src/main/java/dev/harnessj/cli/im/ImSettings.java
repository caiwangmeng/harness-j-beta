package dev.harnessj.cli.im;

import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import dev.harnessj.common.CliDefaults;
import dev.harnessj.common.RepoPaths;
import dev.harnessj.im.ImConfig;
import dev.harnessj.im.ImDefaults;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 飞书配置的装载：找文件 → 解析（JSON 优先，退回 KEY:值 文本）→ 环境变量覆盖 → {@link ImConfig}。
 *
 * <p>放在 harness-cli 而不是契约层，因为契约层必须纯 JDK（不能引 jackson）。
 *
 * <p><b>找不到配置是正常状态，不是错误</b>：返回 {@link ImConfig#disabled()}，装配层据此什么都不做。
 * 飞书是可选能力，缺配置就该静默当成没启用——绝不能在 serve 启动路径上抛异常。
 */
public final class ImSettings {

    private static final dev.harnessj.log.Log log = dev.harnessj.log.Logs.get(ImSettings.class);

    /** 与 ModelConfig 同源：容忍尾逗号/注释的 JSONC 读法（配置文件手写难免带）。 */
    private static final ObjectMapper MAPPER = JsonMapper.builder()
            .enable(JsonReadFeature.ALLOW_TRAILING_COMMA)
            .enable(JsonReadFeature.ALLOW_JAVA_COMMENTS)
            .build();

    /** 已告警过的文件：同一次启动里同一个坏文件只说一遍。 */
    private static final java.util.Set<Path> warned = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** 相对仓库根的默认配置位置（与 harness.conf 同风格：真实密钥不进 git）。 */
    private static final String REL_PATH = "self/feishu/feishu_config.json";

    private ImSettings() {
    }

    /**
     * 装载配置。
     *
     * @param workDir 装配级工作区（用于往上找仓库根的 self/ 目录）
     * @param dataDir .harness 数据目录（允许把配置直接放这儿）
     */
    public static ImConfig load(Path workDir, Path dataDir) {
        // 显式禁用要短路在最前面：连凭据文件都不去读。
        // 这才是"可禁用"的完整含义——不只是不建连接，也包括不产生任何文件访问与告警日志
        // （否则禁用态每次启动仍会因配置格式问题刷 WARN，看着像"禁了但有副作用"）。
        String envSwitch = System.getenv(ImDefaults.ENV_ENABLED);
        if (envSwitch != null && !envSwitch.isBlank() && !truthy(envSwitch)) {
            log.debug("IM 通道被环境变量 {}={} 显式关闭，跳过配置读取", ImDefaults.ENV_ENABLED, envSwitch.strip());
            return ImConfig.disabled();
        }

        for (Path f : candidates(workDir, dataDir)) {
            if (f == null || !Files.isRegularFile(f)) continue;
            Map<String, Object> raw = readAny(f);
            if (raw == null) continue;   // 两级解析都失败：跳过，别拿半截配置起连接

            Map<String, Object> merged = withEnv(raw);
            // 读到了含凭据的文件就视为"要用飞书"——不必再额外写 enabled:true。
            // 与"默认关闭"不冲突：没有这个文件时根本走不到这里，ImConfig 仍是 enabled=false。
            // 想关掉：文件里写 enabled: false，或 export HARNESS_FEISHU=off（后者连文件都不读）。
            merged.putIfAbsent(ImDefaults.KEY_ENABLED, Boolean.TRUE);
            ImConfig c = ImConfig.fromMap(merged);
            if (c.enabled() && !c.ready()) {
                // 显式开了但没凭据：说清楚，否则现象是"配了没反应"，最难查。
                log.warn("飞书已启用但凭据不全（需 app_id/app_secret），本次不连接: {}", f);
                return ImConfig.disabled();
            }
            if (c.enabled()) {
                log.info("飞书配置已装载 source={} transport={}；如需关闭：文件写 enabled: false 或 export {}=off",
                        f, c.transport(), ImDefaults.ENV_ENABLED);
            }
            return c;
        }
        // 一个都没读到：保持默认关闭。用 debug——没配飞书的人不该每次启动都被提示。
        log.debug("未找到可用的飞书配置，IM 通道保持关闭（可参考 config/feishu_config.example.json）");
        return ImConfig.disabled();
    }

    /** 候选路径（按优先级，保序去重）。前面命中就用，后面的只是兜底。 */
    static List<Path> candidates(Path workDir, Path dataDir) {
        List<Path> out = new ArrayList<>();
        add(out, System.getenv(ImDefaults.ENV_CONFIG));
        // HARNESS_J_HOME 由 bin/harness-j.sh 导出；没导出时从工作区往上找 self/feishu。
        Path home = child(RepoPaths.expandHome(System.getenv("HARNESS_J_HOME")), "../" + REL_PATH);
        if (home != null) out.add(home);
        if (dataDir != null) out.add(sibling(dataDir.getParent(), "feishu.json"));
        if (workDir != null) {
            out.add(sibling(workDir, REL_PATH));
            out.add(sibling(workDir.getParent(), REL_PATH));
            out.add(sibling(workDir.getParent(), "../" + REL_PATH));
        }
        // 兜底：运行时推断的仓库根（换机器/换账号都能命中）。原先这里是写死的
        // /Users/xxx/... 绝对路径，一旦不在那台机器上就永久落空，且落空得毫无征兆。
        Path root = RepoPaths.repoRoot();
        if (root != null) {
            out.add(root.resolve(REL_PATH).normalize());
            // 推断到的若是 harness-j/ 本身（有人把工程目录当仓库根用），其父目录也试一次
            if (root.getParent() != null) {
                out.add(root.getParent().resolve(REL_PATH).normalize());
            }
        }

        // 去重：workDir 本身、它的父目录、仓库根候选常常指向同一个文件。
        // 不去重的话一个格式写坏的配置会连报 4 遍（实测），既刷屏也让人误以为有 4 个文件。
        return new ArrayList<>(new java.util.LinkedHashSet<>(out));
    }

    /**
     * 一个文件的完整解析：先当 JSON 读，读不动再按 "KEY: 值" 文本读，两级都失败才告警一次。
     *
     * <p>刻意合并两步。早先分开写时，宽松解析成功也撤不掉前一条 WARN，
     * 于是"配置能用"与"配置格式不对"两条互相矛盾的信息同时出现在日志里，反而误导排障。
     */
    private static Map<String, Object> readAny(Path f) {
        String text;
        try {
            text = Files.readString(f);
        } catch (Exception bad) {
            warnOnce(f, "飞书配置读取失败: {} ({})", f, brief(bad));
            return null;
        }

        // ---- 一级：标准 JSON 对象 ----
        JsonNode n = null;
        Exception jsonBad = null;
        try {
            JsonNode parsed = MAPPER.readTree(text);
            if (parsed != null && parsed.isObject()) n = parsed;
        } catch (Exception bad) {
            jsonBad = bad;
        }
        if (n != null) {
            Map<String, Object> out = new LinkedHashMap<>();
            // 键名原样保留：JSON 里写的就是 ImDefaults.KEY_* 的规范形式，
            // 归一化反而会把 dm_mode 之类改成 dmmode（下划线被吞），查不到又静默用默认值。
            n.fields().forEachRemaining(e -> out.put(e.getKey().strip(), scalar(e.getValue())));
            return out.isEmpty() ? null : out;
        }

        // ---- 二级：手写的 "APP ID: cli_xxx" 文本 ----
        // 存在的唯一理由是别逼人为跑通而去改写自己攒下的凭据文件（本机现状就是这种格式，
        // 半角/全角冒号混用）。它只能表达两个字段，所以推荐写法仍是 JSON。
        Map<String, Object> lenient = parseLenient(text);
        if (lenient != null && lenient.containsKey(ImDefaults.KEY_APP_ID)) return lenient;

        warnOnce(f, "飞书配置既不是 JSON 对象、也读不出 app_id，已忽略。期望 JSON（见 config/feishu_config.example.json）"
                        + "或「APP ID: cli_xxx」文本；文件={} 原因={}",
                f, jsonBad == null ? "顶层不是 JSON 对象" : brief(jsonBad));
        return null;
    }

    /** 宽松文本解析；一行 "键 冒号 值"，# 与 // 开头视为注释。 */
    static Map<String, Object> parseLenient(String text) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String line : text.split("\n")) {
            String l = line.strip();
            if (l.isEmpty() || l.startsWith("#") || l.startsWith("//")) continue;
            int i = indexOfSep(l);
            if (i <= 0) continue;
            String key = normalizeKey(l.substring(0, i));
            String val = trimQuotes(l.substring(i + 1));
            if (key.isEmpty() || val.isEmpty()) continue;
            out.put(key, val);
        }
        if (out.isEmpty()) return null;
        log.info("飞书配置按文本格式读取（只认 app_id/app_secret；要 enabled/白名单等开关请改用 JSON）");
        return out;
    }

    /** 冒号分隔符：半角 ':' 与全角 '：' 都认（人手工写的配置两种都会出现）。 */
    private static int indexOfSep(String line) {
        int a = line.indexOf(':');
        int b = line.indexOf('：');
        if (a < 0) return b;
        if (b < 0) return a;
        return Math.min(a, b);
    }

    /**
     * 宽松文本里的键 → 规范键。
     *
     * <p>只做两件事：空白折叠成下划线（{@code "APP ID"} → {@code app_id}）、常见别名归一。
     * 刻意<b>不删</b>下划线也不套用给 JSON——手写文本里键名带空格（"App Secret"），
     * 而规范键带下划线（app_secret），只有"空格转下划线"这一种映射能同时兼容
     * {@code dm_allowlist} 这种本来就已规范的写法。
     *
     * <p>未识别的键原样返回小写下划线形式，交给 {@code ImConfig} 忽略——
     * 新加配置项时这里不必跟着改，只有别名才需要登记。
     */
    static String normalizeKey(String raw) {
        if (raw == null) return "";
        String trimmed = raw.strip();
        // 注释键必须在剥下划线<b>之前</b>判：模板里的 "_说明" 被 replaceAll("^_+") 削成 "说明"，
        // 之后再查 startsWith("_") 永远是 false（守卫形同虚设，单测实测抓到）。
        if (trimmed.isEmpty() || trimmed.startsWith("_") || trimmed.startsWith("#")) return "";
        String k = trimmed.toLowerCase();
        for (String sp : new String[]{"：", ":", "\t", " "}) k = k.replace(sp, "_");
        while (k.contains("__")) k = k.replace("__", "_");
        k = k.replaceAll("^_+|_+$", "");
        if (k.isEmpty()) return "";
        return switch (k) {
            case "appid" -> ImDefaults.KEY_APP_ID;
            case "app_secret", "secret" -> ImDefaults.KEY_APP_SECRET;
            case "allowlist", "dm_allow_list" -> ImDefaults.KEY_DM_ALLOWLIST;
            case "group_allow_list", "group_list" -> ImDefaults.KEY_GROUP_ALLOWLIST;
            case "require_mention_in_group" -> ImDefaults.KEY_REQUIRE_MENTION;
            case "poll_seconds" -> ImDefaults.KEY_PENDING_POLL_SECONDS;
            default -> k;
        };
    }

    /** 去掉值两端可能有的引号（半角/全角/中文弯引号都出现过）。 */
    private static String trimQuotes(String raw) {
        String v = raw.strip();
        while (!v.isEmpty() && isQuoteOpen(v.charAt(0))) v = v.substring(1).strip();
        while (!v.isEmpty() && isQuoteClose(v.charAt(v.length() - 1))) v = v.substring(0, v.length() - 1).strip();
        return v;
    }

    private static boolean isQuoteOpen(char c) {
        return c == '"' || c == '\'' || c == '“' || c == '‘';
    }

    private static boolean isQuoteClose(char c) {
        return c == '"' || c == '\'' || c == '”' || c == '’';
    }

    /** JSON 值 → 标量/列表（复杂对象先留原文字符串，交给 ImConfig 里宽松的 str/list 取值处理）。 */
    private static Object scalar(JsonNode v) {
        if (v == null || v.isNull()) return null;
        if (v.isBoolean()) return v.asBoolean();
        if (v.isInt() || v.isLong()) return v.asLong();
        if (v.isNumber()) return v.asDouble();
        if (v.isArray()) {
            List<String> out = new ArrayList<>();
            for (JsonNode e : v) out.add(e.asText(""));
            return out;
        }
        if (v.isObject()) return v.toString();
        return v.asText("");
    }

    /** 环境变量覆盖：排障时不必改文件（与 harness.conf 的 env 优先同口径）。 */
    private static Map<String, Object> withEnv(Map<String, Object> raw) {
        Map<String, Object> out = new LinkedHashMap<>(raw);
        putIfEnv(out, ImDefaults.KEY_APP_ID, ImDefaults.ENV_APP_ID);
        putIfEnv(out, ImDefaults.KEY_APP_SECRET, ImDefaults.ENV_APP_SECRET);
        String on = System.getenv(ImDefaults.ENV_ENABLED);
        if (on != null && !on.isBlank()) out.put(ImDefaults.KEY_ENABLED, on.strip());
        return out;
    }

    private static void putIfEnv(Map<String, Object> map, String key, String env) {
        String v = System.getenv(env);
        if (v != null && !v.isBlank()) map.put(key, v.strip());
    }

    private static void add(List<Path> list, String raw) {
        if (raw == null || raw.isBlank()) return;
        try {
            Path p = RepoPaths.expandHomePath(raw);   // 允许写 "~/feishu.json"：换账号不用改配置
            if (p != null) list.add(p);
        } catch (Exception bad) {
            // 路径写畸形就跳过：配置装载不该把异常抛给启动流程
        }
    }

    private static Path child(String baseDir, String rel) {
        return baseDir == null || baseDir.isBlank() ? null : sibling(Path.of(baseDir), rel);
    }

    private static Path sibling(Path base, String rel) {
        if (base == null || rel == null) return null;
        try {
            return base.resolve(rel).normalize();
        } catch (Exception bad) {
            return null;
        }
    }

    private static void warnOnce(Path f, String fmt, Object... args) {
        if (warned.add(f)) log.warn(fmt, args);
        else log.debug("（同上，已略）{}", f);
    }

    private static String brief(Exception e) {
        String m = e.getMessage();
        if (m == null) return e.getClass().getSimpleName();
        int nl = m.indexOf('\n');
        if (nl > 0) m = m.substring(0, nl);   // 解析器错误常带一大段原文，日志里只要第一行
        return e.getClass().getSimpleName() + ": " + (m.length() > 160 ? m.substring(0, 160) + "…" : m);
    }

    /** 与 ImConfig 内部同口径（这里单独一份是为了在读文件之前就判掉禁用态）。 */
    private static boolean truthy(String v) {
        String s = v.strip().toLowerCase();
        return s.equals("1") || s.equals("true") || s.equals("yes") || s.equals("on");
    }

    /** 供 /status 类展示：说明当前用的哪份配置（不含密钥）。 */
    public static String configHint(Path workDir, Path dataDir) {
        for (Path f : candidates(workDir, dataDir)) {
            if (f != null && Files.isRegularFile(f)) return f.toString();
        }
        return "无（IM 关闭）；模板见 config/feishu_config.example.json，实际放 " + REL_PATH;
    }

    /** 给装配层日志用：仓库内相对路径。 */
    static String relPath() {
        return REL_PATH + "（模板 " + CliDefaults.DEF_CONFIG_FILE + " 同级 config/feishu_config.example.json）";
    }
}
