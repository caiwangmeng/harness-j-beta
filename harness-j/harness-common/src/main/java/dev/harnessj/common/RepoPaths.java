package dev.harnessj.common;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 工程自身位置的运行时推断：家目录、harness-j 工程根、仓库根（含 harness-front 的那一层）。
 *
 * <p><b>为什么要有这个类</b>：原先 web 目录、飞书配置都靠"写死某台机器某个账号的绝对路径"兜底
 * （如 {@code /Users/xxx/soft/ai/harness-j-beta/...}）。换个账号或换台机器就必然落空，
 * 而且是静默落空——页面表现为"前端 404 / 飞书没配上"，很难一眼归因到那行常量。
 * 这里改成运行时推断，任何机器、任何账号、任何部署目录都能自己找到北。
 *
 * <p>推断优先级（自上而下，取第一个真实存在者）：
 * <ol>
 *   <li>{@code HARNESS_REPO_ROOT} / {@code HARNESS_J_HOME} 环境变量——由 bin/harness-j.sh 导出，
 *       这是常驻 serve 最可靠的说法（jar 会被拷到 ~/.harness/runtime 下运行，代码位置此时没意义）；</li>
 *   <li>代码/jar 所在目录往上爬（IDE、裸 {@code java -jar target/...} 直接起时命中）；</li>
 *   <li>进程 {@code user.dir} 往上爬（在工程目录里手敲命令时命中）；</li>
 *   <li>都没有 → 返回 null，由调用方各自回落（工作区 / user.dir），绝不伪造一个路径出去。</li>
 * </ol>
 *
 * <p>纯 JDK，无第三方依赖（与常量层既有纪律一致）。
 */
public final class RepoPaths {

    /** 仓库根环境变量（{@code harness-j/} 的上一级，含 harness-front、self）。 */
    public static final String ENV_REPO_ROOT = "HARNESS_REPO_ROOT";
    /** 工程根环境变量（{@code harness-j/} 本身，含 pom.xml、bin/）。与 bin/*.sh 里的同名变量一致。 */
    public static final String ENV_REPO_HOME = "HARNESS_J_HOME";
    /** 前端目录相对仓库根的固定位置（同时用作 workDir 的兄弟目录名）。 */
    public static final String REL_WEB_DIR = "harness-front/harness-h5";
    /** 往上爬的层数上限：防符号链接环，也避免在家目录这种浅层位置上误判。 */
    private static final int MAX_UP = 8;

    private RepoPaths() {
    }

    /**
     * 当前用户家目录。
     *
     * <p>顺序是 {@code $HOME} 优先、{@code user.home} 兜底，理由有两条：
     * <ol>
     *   <li><b>与脚本侧一致</b>：bin/*.sh 全程用 {@code $HOME}（日志、runtime 副本、pid 文件都在那儿）。
     *       JVM 的 {@code user.home} 在 macOS 上不跟随 HOME——实测 {@code HOME=/tmp/fakehome java}
     *       仍报 {@code user.home=/Users/xxx}（JDK 走 getpwuid/NSHomeDirectory 而非环境变量）。
     *       以 user.home 为准的话，"把 HOME 指到别处做隔离/多账号并行"时 Java 与 shell 就会各写一处。</li>
     *   <li><b>跨生态惯例</b>：libuv(os.homedir)/Go 的 os.UserHomeDir/git 都是 HOME 优先。</li>
     * </ol>
     *
     * <p>HOME 被设成不存在的目录（cron 里 {@code HOME=/} 这类）时不采信，退回 user.home——
     * 否则路径会落到文件系统根部。
     *
     * <p>最后兜底 {@code user.dir}：宁可工作目录当 home，也绝不能返回空串——空串拼出来的
     * 是 {@code "/xxx"} 这种畸形路径，会直接写到根目录去。
     */
    public static String home() {
        String h = usableDir(env("HOME"));
        if (h != null) return h;
        h = usableDir(env("USERPROFILE"));
        if (h != null) return h;
        h = usableDir(sysProp("user.home"));
        if (h != null) return h;
        h = usableDir(sysProp("user.dir"));
        return h != null ? h : ".";   // 全拿不到（极端受限环境）：宁可相对当前目录，也绝不返回空串
    }

    /** 值可用且指向真实目录时返回它，否则 null。 */
    private static String usableDir(String v) {
        if (v == null || v.isEmpty() || "/".equals(v)) return null;   // HOME=/ 这类脏值不收
        try {
            return Files.isDirectory(Path.of(v)) ? v : null;
        } catch (Exception bad) {
            return null;   // 畸形路径字符串（含非法字符）不该让取值流程炸掉
        }
    }

    /**
     * 展开开头的 {@code ~}（含 Windows 的 {@code ~\x}）。只认开头，中间的 {@code ~} 属文件名一部分不动。
     *
     * @return null/空白原样返回 null（调用方据此判"没配置"）
     */
    public static String expandHome(String raw) {
        if (raw == null) return null;
        String s = raw.strip();
        if (s.isEmpty()) return null;
        if (s.equals("~")) return home();
        if (s.startsWith("~/") || s.startsWith("~" + File.separator)) return home() + s.substring(1);
        return s;
    }

    /** 展开 {@code ~} 并转 Path；无效输入返回 null。 */
    public static Path expandHomePath(String raw) {
        String s = expandHome(raw);
        return s == null ? null : Paths.get(s).toAbsolutePath().normalize();
    }

    /**
     * 配置值里的路径占位展开：开头的 {@code ~}，以及 {@code $HOME}/{@code ${HOME}}、
     * {@code $HARNESS_REPO_ROOT}/{@code ${HARNESS_REPO_ROOT}}、{@code $HARNESS_J_HOME}/{@code ${HARNESS_J_HOME}}。
     *
     * <p><b>刻意用白名单而不是通用 env 替换</b>：harness.conf / harness.json 里会写 API key、
     * base URL 这类可能含 {@code $} 的值（{@code sk-ab$cd}），通用地展开 {@code $xxx} 会把密钥改样，
     * 表现为"配了 key 却 401"这种极难归因的故障。所以只认这几个路径类变量。
     *
     * <p>为什么 Java 侧也要做一遍：{@code config/harness.conf} 是 shell 语法，脚本 source 时
     * 会自动展开，但 Java 的 {@code Assemble.loadConf()} 是逐行 {@code k=v} 自解析——不做展开的话，
     * 用 IDE / 裸 {@code java -jar} 起进程时 conf 里的 {@code $HOME/...} 就成了字面量路径，
     * 与脚本启动的结果不一致。
     *
     * @param raw 原值（可空）
     * @return 展开后的值；{@code raw} 为 null/空白时返回 null
     */
    public static String expandVars(String raw) {
        if (raw == null) return null;
        String s = raw.strip();
        if (s.isEmpty()) return null;
        // 门槛：只有"看着像路径"的值才展开（以 ~ / $ / . 开头，或 Windows 盘符 C:\ 形式）。
        // 这么做是为了彻底避开 API key —— 密钥不会以这些字符起头，就不会被替换误伤
        // （把 key 里的 $xxx 改掉，表现为"配了 key 却 401"，极难归因）。
        if (!looksLikePath(s)) return s;
        s = expandHome(s);   // 开头的 ~（含 ~\ 形式）
        for (String[] kv : new String[][]{
                {"$HOME", home()}, {"${HOME}", home()},
                {"$USERPROFILE", home()}, {"${USERPROFILE}", home()}}) {
            s = s.replace(kv[0], kv[1]);
        }
        s = replaceVar(s, ENV_REPO_HOME, projectHome());
        s = replaceVar(s, ENV_REPO_ROOT, repoRoot());
        return s;
    }

    /** 值是否"像路径"：见 {@link #expandVars} 的门槛说明。 */
    private static boolean looksLikePath(String s) {
        if (s.startsWith("~") || s.startsWith("/") || s.startsWith("./") || s.startsWith("../")
                || s.startsWith("$")) return true;
        return s.length() >= 3 && Character.isLetter(s.charAt(0)) && s.charAt(1) == ':'
                && (s.charAt(2) == '\\' || s.charAt(2) == '/');
    }

    /** {@code $NAME} 与 {@code ${NAME}} 两种写法都换；解析不出目标目录时原样留着（交调用方判存在性）。 */
    private static String replaceVar(String s, String name, Path value) {
        if (value == null) return s;
        return s.replace("$" + name, value.toString()).replace("${" + name + "}", value.toString());
    }

    /** 是否 Windows。用于空设备名、可执行文件后缀等平台差异分支。 */
    public static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    /**
     * 丢弃子进程 stdin 的空设备：Unix 是 {@code /dev/null}，Windows 是 {@code NUL}。
     *
     * <p>写死 {@code /dev/null} 的话，Windows 上 ProcessBuilder 的重定向会在 start() 抛异常，
     * 表现为工具直接不可用（而不是降级），排查成本极高。
     */
    public static String nullDevice() {
        return isWindows() ? "NUL" : "/dev/null";
    }

    /**
     * harness-j 工程根（含 {@code pom.xml} 与 {@code harness-cli/} 的那层）。找不到返回 null。
     */
    public static Path projectHome() {
        Path byEnv = existing(env(ENV_REPO_HOME));
        if (isProjectHome(byEnv)) return byEnv;
        // env 给的可能是仓库根（有人在上一层 export 过），也可能是 harness-j 的子目录，都试一下
        Path home = isProjectHome(byEnv) ? byEnv : upFind(byEnv, RepoPaths::isProjectHome);
        if (home != null) return home;
        Path code = upFind(codeLocation(), RepoPaths::isProjectHome);
        if (code != null) return code;
        return upFind(cwd(), RepoPaths::isProjectHome);
    }

    /**
     * 仓库根（{@code harness-j/} 的上一级，含 {@code harness-front/}）。找不到返回 null。
     *
     * <p>刻意不把"没找到"降级成"当前目录"：单模块构建、把 harness-j 目录改名成别的工程用时，
     * 降级出来的路径指向的是不相干的地方，反而比 null 更难查——null 让调用方走自己的回落链。
     */
    public static Path repoRoot() {
        Path byEnv = existing(env(ENV_REPO_ROOT));
        if (isRepoRoot(byEnv)) return byEnv;
        Path byProbe = upFind(byEnv, RepoPaths::isRepoRoot);
        if (byProbe != null) return byProbe;
        // 常见形态：harness-j 与 harness-front 同级；或 harness-j 自身就是仓库根（前端在内部目录）
        Path home = projectHome();
        if (home != null) {
            if (isRepoRoot(home)) return home;
            Path parent = home.getParent();
            if (isRepoRoot(parent)) return parent;
        }
        Path byCode = upFind(codeLocation(), RepoPaths::isRepoRoot);
        if (byCode != null) return byCode;
        return upFind(cwd(), RepoPaths::isRepoRoot);
    }

    /** 仓库根下的相对路径；{@code root == null} 时返回 null（调用方自行回落）。 */
    public static Path repoFile(String... rel) {
        Path root = repoRoot();
        if (root == null || rel == null || rel.length == 0) return null;
        Path out = root;
        for (String seg : rel) {
            if (seg == null || seg.isEmpty()) continue;
            out = out.resolve(seg);
        }
        return out.normalize();
    }

    /** 工程根下的相对路径；{@code home == null} 时返回 null。 */
    public static Path projectFile(String... rel) {
        Path home = projectHome();
        if (home == null || rel == null || rel.length == 0) return null;
        Path out = home;
        for (String seg : rel) {
            if (seg == null || seg.isEmpty()) continue;
            out = out.resolve(seg);
        }
        return out.normalize();
    }

    /**
     * 前端（harness-h5）目录候选，按优先级排好；<b>不保证存在</b>，由调用方挑存在的用。
     *
     * @param workDir 装配级工作区（可空）——工作区的兄弟目录、以及工作区自身往下，都是常见布局
     */
    public static java.util.List<Path> webDirCandidates(Path workDir) {
        java.util.List<Path> out = new java.util.ArrayList<>();
        addExisting(out, env(ENV_WEB_DIR));
        if (workDir != null) {
            out.add(workDir.resolveSibling(REL_WEB_DIR).normalize());
            out.add(workDir.resolve(REL_WEB_DIR).normalize());
        }
        Path root = repoRoot();
        if (root != null) out.add(root.resolve(REL_WEB_DIR).normalize());
        Path home = projectHome();
        if (home != null) {
            out.add(home.resolve(REL_WEB_DIR).normalize());              // 前端挪进工程内的布局
            if (home.getParent() != null) out.add(home.getParent().resolve(REL_WEB_DIR).normalize());
        }
        out.add(Paths.get(home(), REL_WEB_DIR).normalize());              // 家目录下的老约定
        // 去重（保序）：这些候选在典型布局里常常指向同一个目录
        java.util.List<Path> uniq = new java.util.ArrayList<>();
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();
        for (Path p : out) {
            if (p != null && seen.add(p.toString())) uniq.add(p);
        }
        return uniq;
    }

    /** web 目录的环境变量覆盖名（与 CliDefaults.DEF_WEB_DIR_ENV 同值；此处内联以避免反向依赖语义漂移）。 */
    private static final String ENV_WEB_DIR = CliDefaults.DEF_WEB_DIR_ENV;

    // ---------- 内部工具 ----------

    /** 进程当前目录（{@code user.dir}）。 */
    public static Path cwd() {
        String d = sysProp("user.dir");
        return d == null ? null : Paths.get(d).toAbsolutePath().normalize();
    }

    /**
     * 代码所在目录：从自身 jar/classes 目录定位。
     *
     * <p>注意 bin/harness-j.sh 会把 fat jar 拷到 {@code ~/.harness/runtime} 再跑（防重编译打断
     * 正在跑的进程），此时这里拿到的是副本目录、推不出工程根——所以 env 优先级必须在这里之上。
     */
    static Path codeLocation() {
        try {
            Path c = Paths.get(RepoPaths.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI());
            return Files.isDirectory(c) ? c : c.getParent();
        } catch (Throwable ignore) {
            return null;   // 模块化/内嵌等场景拿不到 codeSource，属正常，交给后面的推断
        }
    }

    /** 从 start 自身开始往上找第一个满足谓词的目录。 */
    private static Path upFind(Path start, java.util.function.Predicate<Path> p) {
        Path cur = start;
        for (int i = 0; cur != null && i < MAX_UP; i++, cur = cur.getParent()) {
            if (p.test(cur)) return cur;
        }
        return null;
    }

    /** harness-j 工程根特征：有 pom.xml 且有 harness-cli/（多模块 reactor 的硬指标）。 */
    private static boolean isProjectHome(Path p) {
        if (p == null || !Files.isDirectory(p)) return false;
        boolean pom = Files.isRegularFile(p.resolve("pom.xml"));
        boolean cli = Files.isDirectory(p.resolve("harness-cli"));
        if (pom && cli) return true;
        // 单模块 checkout 或 jar 里没有 pom.xml：退而认 bin/harness-j.sh 这个启动器
        return Files.isRegularFile(p.resolve("bin").resolve("harness-j.sh"));
    }

    /** 仓库根特征：有 harness-front/（前端同级目录）或 self/ 或 .git/。 */
    private static boolean isRepoRoot(Path p) {
        if (p == null || !Files.isDirectory(p)) return false;
        return Files.isDirectory(p.resolve("harness-front"))
                || Files.isDirectory(p.resolve("self"))
                || Files.isDirectory(p.resolve(".git"));
    }

    private static void addExisting(java.util.List<Path> out, String raw) {
        Path p = expandHomePath(raw);
        if (p != null) out.add(p);
    }

    private static Path existing(String raw) {
        Path p = expandHomePath(raw);
        return p != null && Files.exists(p) ? p : null;
    }

    private static String sysProp(String key) {
        try {
            String v = System.getProperty(key);
            return v == null || v.isBlank() ? null : v;
        } catch (SecurityException deny) {
            return null;
        }
    }

    private static String env(String key) {
        if (key == null) return null;
        try {
            String v = System.getenv(key);
            return v == null || v.isBlank() ? null : v;
        } catch (SecurityException deny) {
            return null;
        }
    }
}
