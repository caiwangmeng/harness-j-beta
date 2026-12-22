package dev.harnessj.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.harnessj.common.FlushDefaults;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 停服脚本 SIGKILL 分支补记 {@code process_exit} 的构建期门禁。
 *
 * <p><b>背景</b>：event 表里那条 {@code process_exit} 原本只由<b>被停的 JVM 自己</b>写
 * （{@link FlushSinks}）。走到 {@code harness-j-stop.sh} 的 {@code kill -9} 时那个进程已被掐死，
 * 于是事后翻库有两种现象相同、成因完全不同的情况（"优雅停但记录留在 -wal 里" vs "强杀丢数据"），
 * 无法区分。脚本因此在动用 SIGKILL <b>之前</b>代笔一条 {@code degraded=true} 的记录。
 *
 * <p><b>为什么这条约定必须有测试</b>：脚本与 Java 之间是<b>字符串</b>约定（{@code CR-11.2} 禁止
 * 脚本依赖编译产物），改一侧另一侧不会有任何报错。而失效方式恰是最难归因的那种"静默"：
 * Java 侧改了 {@code EV_PROCESS_EXIT} 的值 → 脚本按旧名查询永远查不到行 → 代笔记录里的
 * {@code overrideOfSelfReport} 消失，读库的人以为"这个进程连报告都没写出来"；
 * 反过来只改 Java 不改脚本 → 脚本写进去的行按新名字根本查不到，等于白写。
 * 与"强杀丢数据"这个待排查症状<b>同形</b>，故必须钉在构建期（与 {@code FlushOwnershipTest} 同法）。
 *
 * <p>本测试同时用真实 sqlite3 跑一遍脚本里的函数（{@code HARNESS_STOP_LIB=1} 只装函数不动进程），
 * 覆盖三个实弹开发期踩到的坑：payload 少闭合括号写出非法 JSON、
 * {@code src<>'stop-script'} 的三值逻辑把自述行全滤掉、
 * {@code PRAGMA busy_timeout=} 回显数字污染按位置取值的解析。
 */
class StopExitRecordTest {

    private static final ObjectMapper M = new ObjectMapper();
    /**
     * 一个<b>确认不存在</b>的 pid：让 proc_dir_arg/proc_cwd 两跳都落空，库定位必定走
     * HARNESS_WORK_DIR 兜底，从而不可能把记录写进真实工作区的库（本测试跑在开发机上，
     * 污染现役 harness.db 不可接受）。刻意不写死 999999 —— 那是"在 macOS 上肯定没人用"的数，
     * 而 Linux 把 pid_max 调到 4194304 后它完全可能活着，那样测试就会往那个无辜进程的工作区插一行。
     */
    private static int deadPidCache;

    private static int deadPid() {
        if (deadPidCache != 0) return deadPidCache;      // 整个类共用一个：两次探测若取到不同值，
        // 写进去的 pid 与断言里的对不上会无端飘红
        java.util.Set<Long> live = ProcessHandle.allProcesses().map(ProcessHandle::pid)
                .collect(java.util.stream.Collectors.toSet());
        int picked = -1;
        // 从高处往下找第一个空位：macOS 的 pid 上限是 99999，所以这里几乎必然一轮就命中；
        // 仍写循环是因为 Linux 的 pid_max 可配到 419 万，硬编码"肯定没人用"的数早晚会踩空。
        for (int pid = 999_999; pid > 400_000; pid--) {
            if (!live.contains((long) pid)) { picked = pid; break; }
        }
        assertTrue(picked > 0, "40万~100万 号 pid 全被占用，无法为测试选定安全 pid");
        deadPidCache = picked;
        return picked;
    }

    // ---------- 1. 跨语言字面量一致 ----------

    @Test
    void 脚本侧字面量必须与FlushDefaults一致() throws IOException {
        String stop = read(stopScript());
        assertEquals(FlushDefaults.EV_PROCESS_EXIT,
                literal(stop, "EV_TYPE"), "harness-j-stop.sh 里的 EV_TYPE 与 FlushDefaults.EV_PROCESS_EXIT 不一致");
        assertEquals(FlushDefaults.PROCESS_SCOPE,
                literal(stop, "EV_SCOPE"), "harness-j-stop.sh 里的 EV_SCOPE 与 FlushDefaults.PROCESS_SCOPE 不一致");
    }

    /**
     * 强杀窗口必须与 Java 侧声明的对端常量吻合。
     *
     * <p>脚本原来把等待写成字面量 {@code 20 × 0.25s}，只在注释里说"这是 5s"；而 C-CONST-G
     * 断言的是 Java 侧两个常量之比。有人把步长改成 0.5s（窗口实际变 10s）而忘了改
     * {@code DEF_STOP_SIGTERM_WINDOW_MS}，Java 侧断言照旧通过，强杀记录的 totalMs 却说谎。
     */
    @Test
    void 脚本等待窗口须等于声明的SIGTERM窗口() throws IOException {
        String stop = read(stopScript());
        String ticks = literal(stop, "STOP_TICKS");
        assertNotNull(ticks, "找不到 STOP_TICKS（等待循环被改写，本测试失去对象）");
        // 步长只允许出现一处（秒），毫秒值必须由它换算 —— 否则改一个忘一个就会漂移
        assertTrue(stop.contains("STOP_TICK_S="), "找不到 STOP_TICK_S：窗口步长没走统一变量");
        String secs = literal(stop, "STOP_TICK_S");
        double windowMs = Integer.parseInt(ticks) * (Double.parseDouble(secs) * 1000);
        assertEquals(FlushDefaults.DEF_STOP_SIGTERM_WINDOW_MS, windowMs, 0.001,
                "脚本的 TERM 等待窗口(" + windowMs + "ms) ≠ DEF_STOP_SIGTERM_WINDOW_MS("
                        + FlushDefaults.DEF_STOP_SIGTERM_WINDOW_MS + "ms)：两侧必须同步改");
    }

    // ---------- 2. 顺序契约：留痕必须早于下手 ----------

    @Test
    void 补记必须发生在SIGKILL之前且只在强杀分支() throws IOException {
        String stop = read(stopScript());
        // 锚点取那句终端输出而不是字面量"未响应 SIGTERM"：后者也出现在 payload 的 note 里
        // （在函数体内、位置更靠前），拿它当锚点会让顺序断言永远"失败"在一个不存在的问题上。
        int echo = stop.indexOf("已 SIGKILL");
        assertTrue(echo > 0, "找不到 SIGKILL 分支的出口行（脚本被改写，本测试失去对象）");
        String before = stop.substring(0, echo);
        int rec = before.lastIndexOf("record_exit \"$p\"");
        assertTrue(rec > 0,
                "SIGKILL 之前没有调用 record_exit —— 事后将无法区分\"优雅停\"与\"强杀丢数据\"（本需求的核心）");
        int kill = stop.indexOf("pkill_tree \"$p\"", rec);
        assertTrue(kill > 0 && kill < echo,
                "record_exit 必须紧邻 pkill_tree 之前：进程被杀后 ps/lsof 拿不到 --dir 与 cwd，"
                        + "工作区只能靠调用方传进来的 HARNESS_WORK_DIR 猜，实测多工作区并存时会写错库");
        // 优雅路径不得插这一刀，否则"正常停服"也会留下一条 degraded=true 的假强杀记录
        long calls = java.util.regex.Pattern.compile("(?m)^\\s*record_exit\\s+\"\\$p\"")
                .matcher(stop).results().count();
        assertEquals(1, calls, "record_exit 应当在强杀分支被调用恰好一次（多处调用会让优雅停机也落下强杀标记）");
    }

    /** 库定位的三级优先：装配层真正认的是命令行 {@code --dir}（{@code Assemble.build} 里它压过 cwd）。 */
    @Test
    void 工作区判定须先dir参数后cwd() throws IOException {
        String stop = read(stopScript());
        int dirFn = stop.indexOf("proc_dir_arg()");
        int loop = stop.indexOf("for cand in", dirFn);
        assertTrue(dirFn > 0 && loop > dirFn, "找不到 proc_dir_arg 或它没进候选链");
        String cands = stop.substring(loop, stop.indexOf("done", loop));
        int atDir = cands.indexOf("proc_dir_arg");
        int atCwd = cands.indexOf("proc_cwd");
        int atEnv = cands.indexOf("WORK_DIR_HINT");
        assertTrue(atDir >= 0 && atDir < atCwd && atCwd < atEnv,
                "候选顺序应为 --dir → cwd → $HARNESS_WORK_DIR（装配层认 --dir 优先，只按 cwd 会把记录写进错误的库）");
    }

    /**
     * 取证视图（{@code harness-j-log.sh exit}）必须按<b>同一套</b>字面量判读。
     *
     * <p>写侧对了、读侧错了同样等于没有：那条视图靠 {@code '$.source'='stop-script'} 区分
     * "JVM 自述"与"脚本代笔"，一旦脚本改了 {@code EV_SOURCE} 而视图里的字面量没跟着改，
     * 代笔行就会被显示成"jvm自述"—— 恰好把本次需求要消灭的那个歧义原样还回去。
     */
    @Test
    void 取证视图须与写入侧共用同一套哨兵() throws IOException {
        Path logSh = repoRoot().resolve("bin/harness-j-log.sh");
        assertTrue(Files.isRegularFile(logSh), "harness-j-log.sh 不在了: " + logSh);
        String view = read(logSh);
        String stop = read(stopScript());
        String source = literal(stop, "EV_SOURCE");
        assertNotNull(source, "harness-j-stop.sh 里的 EV_SOURCE 赋值丢了");
        assertTrue(view.contains("'" + source + "'"),
                "harness-j-log.sh 的 exit 视图没有按 source='" + source + "' 判读，会把代笔记录显示成自述");
        assertTrue(view.contains(FlushDefaults.EV_PROCESS_EXIT),
                "exit 视图查的 type 与 FlushDefaults.EV_PROCESS_EXIT 不一致");
        assertTrue(view.contains(FlushDefaults.PROCESS_SCOPE) || view.contains("type='process_exit'"),
                "exit 视图必须限定进程级事件，否则会把会话事件混进停服体检");
    }

    // ---------- 3. 真跑：落库形状与幂等 ----------

    @Test
    void 无自述记录时代笔出一条合法的degraded记录(@TempDir Path tmp) throws Exception {
        assumeRunnable();
        Path db = mkDb(tmp);
        long old = nowMs() - 3_600_000;
        // 上一次退出留下的<b>旧</b>自述（1 小时前）：绝不能让它免除本次代笔，
        // 否则"这个库以前干净停过"会让本功能对"这次被强杀"永久失明
        exec(db, "insert into event(session_id,type,payload,ts) values('" + FlushDefaults.PROCESS_SCOPE
                + "','" + FlushDefaults.EV_PROCESS_EXIT + "',"
                + "json('{\"degraded\":false,\"pid\":777}')," + old + ");");
        assertEquals(1, count(db, "select count(*) from event;"), "预置行没写进去");

        long t0 = nowMs();
        int rc = callRecordExit(db, t0, 5251);
        assertEquals(0, rc, "record_exit 应返回 0（已落库），stderr 见 surefire 输出");

        List<String> after = query(db, "select payload from event where seq>1;");
        assertEquals(1, after.size(), "应恰好新增 1 条（多出来说明幂等失效）");
        JsonNode n = M.readTree(after.get(0));      // 不是合法 JSON 就在这一步炸 —— 正是要防的坑
        assertTrue(n.get("degraded").asBoolean(), "强杀记录必须 degraded=true");
        assertEquals("stop-script", n.get("source").asText(), "缺 source 标记会让代笔记录混进 JVM 自述里");
        assertEquals(FlushDefaults.PROCESS_SCOPE + "|process-exit", n.get("scope").asText());
        assertEquals(5251, n.get("totalMs").asInt(), "totalMs 应是实测等待毫秒，别写死标称窗口");
        assertEquals(deadPid(), n.get("pid").asInt());
        assertTrue(n.has("steps") && n.has("pending"), "steps/pending 与 FlushSinks 的字段形状对齐");
        assertEquals("failed", n.path("steps").path("stop-sigterm").path("status").asText());
        assertFalse(n.has("logTails"), "脚本读不到 JVM 的日志缓冲，<b>不该</b>伪造这个字段"
                + "（缺它也是\"外人代笔\"的判据之一）");
    }

    @Test
    void 同一轮重复调用不得叠记录(@TempDir Path tmp) throws Exception {
        assumeRunnable();
        Path db = mkDb(tmp);
        long t0 = nowMs();
        assertEquals(0, callRecordExit(db, t0, 5251));
        assertEquals(1, count(db, "select count(*) from event;"));
        // 第二次（模拟多实例重试/人工再跑）必须命中判重
        callRecordExit(db, t0, 5251);
        assertEquals(1, count(db, "select count(*) from event;"),
                "同轮二次调用又写了一条：判重条件里的 pid/ts 比较失效（曾因为 PRAGMA 回显数字把取值错位）");
    }

    @Test
    void 窗口内已有自述时仍留痕并标注覆盖关系(@TempDir Path tmp) throws Exception {
        assumeRunnable();
        Path db = mkDb(tmp);
        long t0 = nowMs();
        exec(db, "insert into event(session_id,type,payload,ts) values('" + FlushDefaults.PROCESS_SCOPE
                + "','" + FlushDefaults.EV_PROCESS_EXIT + "',"
                + "json('{\"degraded\":false,\"pid\":1}')," + (t0 + 300) + ");");
        assertEquals(0, callRecordExit(db, t0, 5251));

        List<String> mine = query(db, "select payload from event where seq>1;");
        assertEquals(1, mine.size());
        JsonNode n = M.readTree(mine.get(0));
        assertTrue(n.get("degraded").asBoolean());
        // 自述很可能写着 degraded=false（flush 步骤都成功、只是进程没退出）。跳过不写就等于
        // 让库里留下"一次干净的优雅停机"——那是主动撒谎，比多一行记录糟糕得多。
        assertTrue(n.has("overrideOfSelfReport"),
                "必须记下被覆盖的自述行，否则读库的人看到同一进程两条 process_exit 无从判断谁可信");
        // 类型必须仍是布尔：SQLite 的 json_extract 会把 JSON 布尔取成 0/1，脚本若原样回写
        // 就变成字符串 "false" —— 而读库的人按 degraded=1 过滤强杀记录，字符串匹配不上。
        JsonNode od = n.path("overrideOfSelfReport").path("degraded");
        assertTrue(od.isBoolean(), "overrideOfSelfReport.degraded 必须是布尔，实际是 " + od.getNodeType());
        assertFalse(od.asBoolean());
    }

    /**
     * 坏 payload 不能把整条查询打空。
     *
     * <p>SQLite 对畸形 JSON 调 {@code json_extract} 是<b>报错</b>而非返回 NULL，而 event 表里
     * 混着历史手写的非 JSON 行（{@code SqliteSessionStore} 对 payload 无 CHECK）。没有
     * {@code json_valid} 防护时一条坏行就让"查自述"空手而归 → 静默退化成"查不到自述记录"，
     * 恰好冒充本功能要报的那个症状。
     */
    @Test
    void 库里混有非法JSON仍须判出自述(@TempDir Path tmp) throws Exception {
        assumeRunnable();
        Path db = mkDb(tmp);
        long t0 = nowMs();
        exec(db, "insert into event(session_id,type,payload,ts) values"
                + "('" + FlushDefaults.PROCESS_SCOPE + "','" + FlushDefaults.EV_PROCESS_EXIT + "','{oops'," + (t0 - 1000) + ");");
        exec(db, "insert into event(session_id,type,payload,ts) values"
                + "('" + FlushDefaults.PROCESS_SCOPE + "','" + FlushDefaults.EV_PROCESS_EXIT + "',null," + (t0 - 900) + ");");
        exec(db, "insert into event(session_id,type,payload,ts) values('" + FlushDefaults.PROCESS_SCOPE
                + "','" + FlushDefaults.EV_PROCESS_EXIT + "',json('{\"degraded\":true,\"pid\":2}')," + (t0 + 200) + ");");
        assertEquals(0, callRecordExit(db, t0, 5251));
        List<String> mine = query(db, "select payload from event where seq>3;");
        assertEquals(1, mine.size());
        JsonNode n = M.readTree(mine.get(0));
        JsonNode od = n.path("overrideOfSelfReport").path("degraded");
        assertTrue(od.isBoolean() && od.asBoolean(),
                "坏 json 行让自述查询整体失败 → 退化成\"没有自述\"，与真丢数据同形");
    }

    /** lib 模式只装函数，绝不能碰任何进程（否则 mvn test 会随机打断并发会话的工具子进程）。 */
    @Test
    void lib模式装载脚本不得杀任何进程(@TempDir Path tmp) throws Exception {
        assumeRunnable();
        Path marker = tmp.resolve("alive");
        Process sleeper = new ProcessBuilder("bash", "-c", "sleep 30; echo x >" + marker).start();
        try {
            Path db = mkDb(tmp);
            callRecordExit(db, nowMs(), 1);        // 内部已 source 过脚本
            assertTrue(sleeper.isAlive(), "source 脚本时把别的进程带走了 —— HARNESS_STOP_LIB 闸门失效");
            assertEquals(1, count(db, "select count(*) from event where type='" + FlushDefaults.EV_PROCESS_EXIT + "';"));
        } finally {
            sleeper.destroyForcibly();
        }
    }

    // ---------- helpers ----------

    private static Path stopScript() {
        Path p = repoRoot().resolve("bin/harness-j-stop.sh");
        assertTrue(Files.isRegularFile(p), "停服脚本不在了（改名/挪目录会让本测试静默失去对象）: " + p);
        return p;
    }

    /**
     * 取脚本里的顶层赋值：{@code EV_TYPE="process_exit"}、{@code STOP_TICKS=20}、{@code STOP_TICK_S=0.25}
     * 都认（引号可选——数字常量本来就不带，强行要求引号会让断言"找不到常量"而误报）。
     */
    private static String literal(String src, String var) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?m)^\\s*" + var + "=(?:\"([^\"]*)\"|([^\\s;\"#]+))").matcher(src);
        if (!m.find()) return null;
        return m.group(1) != null ? m.group(1) : m.group(2);
    }

    /**
     * 行为校验需要 bash + sqlite3。缺任一个就<b>跳过</b>而非失败：本机 sqlite3 由系统自带，
     * 但极简容器镜像里可能没有，那种环境下"停服补记"整条链路本来就不成立，判红只会让人去装包。
     */
    private static void assumeRunnable() {
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isRegularFile(Path.of("/bin/bash")),
                "无 bash，跳过脚本行为校验");
        try {
            shOut("sqlite3", ":memory:", "select json_valid('{\"a\":1}');");
        } catch (Throwable no) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false,
                    "sqlite3 不可用或其构建未开 JSON 扩展，跳过脚本行为校验：" + no.getMessage());
        }
    }

    private static long nowMs() {
        return System.currentTimeMillis();
    }

    private static Path mkDb(Path tmp) throws Exception {
        Path dir = tmp.resolve("ws").resolve(".harness");
        Files.createDirectories(dir);
        Path db = dir.resolve("harness.db");
        int rc = sh("sqlite3", db.toString(),
                "create table event(seq INTEGER PRIMARY KEY AUTOINCREMENT,"
                        + " session_id TEXT, type TEXT, payload TEXT, ts INTEGER);");
        assertEquals(0, rc, "sqlite3 建表失败");
        return db;
    }

    /** 通过 lib 缝调用脚本内的 record_exit；返回它的退出码。 */
    private static int callRecordExit(Path db, long t0, int waitMs) throws IOException, InterruptedException {
        Path ws = db.getParent().getParent();
        String script = "export HARNESS_STOP_LIB=1\n"
                + "export HARNESS_WORK_DIR='" + ws + "'\n"
                + ". '" + stopScript() + "' --probe-only\n"
                + "STOP_WAIT_MS=" + waitMs + "\n"
                + "record_exit " + deadPid() + " " + t0 + "\n";
        Path f = db.getParent().resolve("call.sh");
        Files.writeString(f, script);
        return sh("bash", f.toString());
    }

    /** 预置数据用：INSERT 没有返回行，不能走 {@link #query}（那里断言"输出必须是查询结果"）。 */
    private static void exec(Path db, String sql) throws Exception {
        shOut("sqlite3", db.toString(), sql);
    }

    private static List<String> query(Path db, String sql) throws Exception {
        String out = shOut("sqlite3", db.toString(), sql);
        return out.isBlank() ? List.of()
                : java.util.Arrays.stream(out.split("\n")).filter(x -> !x.isBlank()).toList();
    }

    private static int count(Path db, String sql) throws Exception {
        String v = shOut("sqlite3", db.toString(), sql).trim();
        assertTrue(v.matches("\\d+"), "sqlite3 返回了非数字（查询报错？）: " + v);
        return Integer.parseInt(v);
    }

    private static int sh(String... cmd) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        assertTrue(p.waitFor(30, TimeUnit.SECONDS), "命令超时: " + String.join(" ", cmd) + "\n" + out);
        if (p.exitValue() != 0) {
            System.err.println("[StopExitRecordTest] " + String.join(" ", cmd) + " rc=" + p.exitValue() + "\n" + out);
        }
        return p.exitValue();
    }

    private static String shOut(String... cmd) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        assertTrue(p.waitFor(30, TimeUnit.SECONDS), "命令超时: " + String.join(" ", cmd));
        assertEquals(0, p.exitValue(), "命令失败: " + String.join(" ", cmd) + "\n" + out);
        return out;
    }

    /** 仓库根判定与 {@code FlushOwnershipTest.repoRoot()} 同法（测试类之间不互相依赖）。 */
    private static Path repoRoot() {
        Path p = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        for (int i = 0; i < 4 && p != null; i++, p = p.getParent()) {
            if (Files.isRegularFile(p.resolve("harness-deps/pom.xml"))) return p;
        }
        throw new IllegalStateException("找不到仓库根（harness-deps/pom.xml），当前 "
                + System.getProperty("user.dir"));
    }

    private static String read(Path f) throws IOException {
        return Files.readString(f);
    }
}
