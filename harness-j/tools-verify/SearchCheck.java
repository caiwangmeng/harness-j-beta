import dev.harnessj.common.ToolDefaults;
import dev.harnessj.common.prompts.ToolPrompts;
import dev.harnessj.ctx.Ctx;
import dev.harnessj.tool.*;
import dev.harnessj.tool.builtin.*;

import java.nio.file.*;
import java.util.List;

/**
 * glob/grep 离线校验：核心断言是"体量无关的有界检索"——大目录不整树扫完，够数即止，不撞 shell 超时。
 */
public class SearchCheck {
    static BaseTool.AskGateway ALLOW = (t, r) -> BaseTool.AskGateway.Verdict.ALLOW;
    static int fail = 0;

    static void ok(boolean c, String m) {
        System.out.println((c ? "  PASS " : "  FAIL ") + m);
        if (!c) fail++;
    }

    public static void main(String[] a) throws Exception {
        Path dir = Files.createTempDirectory("hsearch");
        ToolRegistry reg = new ToolRegistry(new Truncate(dir.resolve(".harness")));
        reg.register(new ReadTool());
        reg.register(new GlobTool());
        reg.register(new GrepTool());
        reg.register(new BashTool());

        System.out.println("engine = " + (Search.rgAvailable() ? "ripgrep(" + Ripgrep.binary() + ")" : "java-walk(rg 未安装)"));

        // 造树：300 个 java 文件 + 深目录，够把"整树扫完"和"够数即止"拉开差距
        for (int i = 0; i < 300; i++) {
            Path sub = dir.resolve("mod" + (i % 30) + "/src/main/java/p" + (i % 7));
            Files.createDirectories(sub);
            Files.writeString(sub.resolve("Cls" + i + ".java"),
                    "package p" + (i % 7) + ";\npublic class Cls" + i + " {\n  // HAYSTACK_" + i + "\n}\n");
        }
        Files.writeString(dir.resolve("notes.txt"), "random text\nHAYSTACK_MARK\ntrailer line\n");

        // 1 glob 命中
        ToolOutput g = reg.execute(Ctx.background(), "s", "c1", dir, "glob", "{\"pattern\":\"*.java\"}", List.of(), ALLOW);
        ok(!g.isError() && g.output().contains(".java") && g.output().contains(dir.toString()),
                "glob 按文件名匹配任意层级: " + first(g.output()));

        // 2 glob 上限收口 + 提前终止
        long t0 = System.nanoTime();
        ToolOutput g2 = reg.execute(Ctx.background(), "s", "c2", dir, "glob",
                "{\"pattern\":\"**/*.java\",\"path\":\"" + dir + "\"}", List.of(), ALLOW);
        long msGlob = (System.nanoTime() - t0) / 1_000_000;
        int n = (int) g2.metadata().getOrDefault("count", 0);
        ok(n == 100 && Boolean.TRUE.equals(g2.metadata().get("truncated"))
                        && g2.output().contains("结果已截断"),
                "glob 撞上限即止并标注截断 (count=" + n + ", " + msGlob + "ms)");

        // 3 glob 无命中不算错误
        ToolOutput g3 = reg.execute(Ctx.background(), "s", "c3", dir, "glob", "{\"pattern\":\"**/*.nope\"}", List.of(), ALLOW);
        ok(!g3.isError() && g3.output().contains("没有匹配结果"), "glob 空结果非错误: " + g3.output());

        // 4 glob path 指向文件 → 明确报错
        ToolOutput g4 = reg.execute(Ctx.background(), "s", "c4", dir, "glob",
                "{\"pattern\":\"*.txt\",\"path\":\"notes.txt\"}", List.of(), ALLOW);
        ok(g4.isError() && g4.output().contains("必须是目录"), "glob 拒绝文件型 path: " + first(g4.output()));

        // 5 grep 命中带行号
        ToolOutput r1 = reg.execute(Ctx.background(), "s", "r1", dir, "grep",
                "{\"pattern\":\"HAYSTACK_MARK\"}", List.of(), ALLOW);
        ok(!r1.isError() && r1.output().contains("notes.txt:") && r1.output().contains("Line 2:"),
                "grep 按文件分组带行号: " + first(r1.output()));

        // 6 grep include 收窄
        ToolOutput r2 = reg.execute(Ctx.background(), "s", "r2", dir, "grep",
                "{\"pattern\":\"HAYSTACK_\",\"include\":\"*.txt\"}", List.of(), ALLOW);
        ok(!r2.isError() && !r2.output().contains(".java"), "grep include 过滤文件类型: " + first(r2.output()));

        // 7 grep 上限收口
        ToolOutput r3 = reg.execute(Ctx.background(), "s", "r3", dir, "grep", "{\"pattern\":\"public class\"}", List.of(), ALLOW);
        ok(Boolean.TRUE.equals(r3.metadata().get("truncated")) && r3.output().contains("结果已截断"),
                "grep 撞上限即止 (matches=" + r3.metadata().get("matches") + ")");

        // 8 grep 正则非法 → 可读错误，不崩
        ToolOutput r4 = reg.execute(Ctx.background(), "s", "r4", dir, "grep", "{\"pattern\":\"[unclosed\"}", List.of(), ALLOW);
        ok(r4.isError() && r4.output().contains("ERR_BAD_PATTERN"), "非法正则转可读错误: " + first(r4.output()));

        // 9 grep 直接指向单文件
        ToolOutput r5 = reg.execute(Ctx.background(), "s", "r5", dir, "grep",
                "{\"pattern\":\"MARK\",\"path\":\"notes.txt\"}", List.of(), ALLOW);
        ok(!r5.isError() && r5.output().contains("Line 2"), "grep 支持 path 传单文件: " + first(r5.output()));

        // 10 目录截断话术不再教模型用 find
        String cap = dev.harnessj.common.prompts.ToolPrompts.READ_DIR_CAP_TMPL;
        ok(cap.contains("glob") && !cap.contains("find <dir>"), "READ_DIR_CAP_TMPL 改指 glob");

        // 11 真·回归：整个家目录（就是撞满 120s 的体量），命中够数即止
        // 家目录取 RepoPaths.home()（$HOME 优先），与运行时工具实际用的口径一致，
        // 否则 HOME 指向别处做隔离验证时，这里扫的和线上扫的不是同一个目录。
        Path home = Path.of(dev.harnessj.common.RepoPaths.home());
        long t1 = System.nanoTime();
        ToolOutput big = reg.execute(Ctx.background(), "s", "b1", home, "glob",
                "{\"pattern\":\"*.md\",\"path\":\"" + home + "\"}", List.of(), ALLOW);
        long msBig = (System.nanoTime() - t1) / 1_000_000;
        ok(msBig < 10_000 && !big.isError() && big.output().contains(".md"),
                "家目录体量 glob 够数即止 (" + msBig + "ms, count=" + big.metadata().get("count") + ")");

        // 12 稀有 pattern 扫全盘：最多撞 DEF_SEARCH_TIMEOUT_MS 并回部分结果，绝不挂到 120s
        long t2 = System.nanoTime();
        ToolOutput rare = reg.execute(Ctx.background(), "s", "b2", home, "glob",
                "{\"pattern\":\"zz-no-such-file-name-xyz.java\",\"path\":\"" + home + "\"}", List.of(), ALLOW);
        long msRare = (System.nanoTime() - t2) / 1_000_000;
        ok(msRare < ToolDefaults.DEF_SEARCH_TIMEOUT_MS + 5_000
                        && (rare.output().contains("没有匹配结果") || rare.output().contains("没扫完")),
                "全盘稀有检索有界收口 (" + msRare + "ms): " + first(rare.output()));

        // 13 schema 必须是合法 JSON（转义写错 = 整次工具调用在 API 侧炸掉）
        com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper();
        for (BaseTool t : List.of(new GlobTool(), new GrepTool(), new ReadTool(), new BashTool())) {
            boolean valid = true;
            String why = "";
            try {
                var node = om.readTree(t.definition().inputSchemaJson());
                valid = node.path("properties").size() > 0;
                why = "props=" + node.path("properties").size() + " required=" + node.path("required");
            } catch (Exception e) {
                valid = false;
                why = e.getMessage();
            }
            ok(valid, "schema 合法 JSON: " + t.name() + " " + why);
        }

        // 14 整树扫描识别：命中才钳超时，误伤普通命令是更糟的失败
        String[][] scans = {
                {"find . -name '*.java'", "true"}, {"find /Users -maxdepth 6 -name x", "true"},
                {"grep -rn TODO src", "true"}, {"grep --include=*.java -r TODO .", "true"},
                {"ls -R .", "true"}, {"fd . src", "true"}, {"set -o pipefail; find /tmp -name a", "true"},
        };
        String[][] safe = {
                {"git grep TODO", "false"}, {"grep TODO notes.txt", "false"}, {"ls -la", "false"},
                {"mvn -q -o compile", "false"}, {"echo find the bug", "false"}, {"sed -i 's/a/b/' x", "false"},
                {"head -5 big.log", "false"}, {"jar tf app.jar", "false"},
        };
        boolean scanAll = true, safeAll = true;
        for (String[] c : scans) if (!BashTool.wholeTreeScan(c[0])) { scanAll = false; System.out.println("    漏判: " + c[0]); }
        for (String[] c : safe) if (BashTool.wholeTreeScan(c[0])) { safeAll = false; System.out.println("    误伤: " + c[0]); }
        ok(scanAll, "find/grep -r/ls -R 全部识别为整树扫描");
        ok(safeAll, "git grep / 单文件 grep / mvn 不被误伤");

        // 15 bash description 必须自带路由表（模型决定敲命令那一刻才读得到它）[OC shell/prompt.ts:100-107]
        String bd = ToolPrompts.BASH_DESCRIPTION;
        ok(bd.contains("glob") && bd.contains("find") && bd.contains("read_file") && bd.contains("web_fetch")
                        && bd.contains(String.valueOf(ToolDefaults.DEF_BASH_SCAN_TIMEOUT_MS / 1000)),
                "bash description 内嵌 工具路由表 + 收口秒数");
        ok(ToolPrompts.BASH_SCHEMA.contains((ToolDefaults.DEF_BASH_TIMEOUT_MS / 1000) + "s")
                        || ToolPrompts.BASH_SCHEMA.contains(String.valueOf(ToolDefaults.DEF_BASH_TIMEOUT_MS / 1000)),
                "bash schema 的超时数字与 ToolDefaults 同源");

        // ===== mode / context / smart-case =====
        // 16 mode=files：只要文件名，不该出现行内容
        ToolOutput mf = reg.execute(Ctx.background(), "s", "m1", dir, "grep",
                "{\"pattern\":\"HAYSTACK_\",\"mode\":\"files\"}", List.of(), ALLOW);
        ok(!mf.isError() && mf.output().contains("个文件命中") && !mf.output().contains("Line ")
                        && !mf.output().contains("package p") && (int) mf.metadata().get("files") == 100,
                "mode=files 只回文件名不收内容: " + first(mf.output()));

        // 17 mode=count：降序 + 总数
        ToolOutput mc = reg.execute(Ctx.background(), "s", "m2", dir, "grep",
                "{\"pattern\":\"package\",\"include\":\"*.java\",\"mode\":\"count\"}", List.of(), ALLOW);
        ok(mc.output().contains("处命中") && mc.output().contains(" = 1") && mc.metadata().get("files") != null,
                "mode=count 给分布: " + first(mc.output()));

        // 18 mode=no_match_files：反向审计
        ToolOutput mn = reg.execute(Ctx.background(), "s", "m3", dir, "grep",
                "{\"pattern\":\"HAYSTACK_MARK\",\"include\":\"Cls1.java\",\"mode\":\"no_match_files\"}",
                List.of(), ALLOW);
        ok(!mn.isError() && mn.output().contains("不含该模式") && mn.output().contains("Cls1.java")
                        && (int) mn.metadata().get("files") == 1,
                "mode=no_match_files 反向列文件: " + first(mn.output()));

        // 19 context：命中行 + 邻接行，且带 -- 分组
        ToolOutput mx = reg.execute(Ctx.background(), "s", "m4", dir, "grep",
                "{\"pattern\":\"HAYSTACK_MARK\",\"context\":1}", List.of(), ALLOW);
        ok(mx.output().contains("Line 2:") && mx.output().contains("L 1-") && mx.output().contains("L 3-")
                        && mx.output().contains("(+/-1 行上下文)"),
                "context 带邻接行: " + first(mx.output()));

        // 20 context 联动收紧上限
        ToolOutput mxc = reg.execute(Ctx.background(), "s", "m5", dir, "grep",
                "{\"pattern\":\"package\",\"include\":\"*.java\",\"context\":2}", List.of(), ALLOW);
        int ctxCap = dev.harnessj.common.ToolDefaults.DEF_SEARCH_GREP_CONTEXT_LIMIT;
        ok((int) mxc.metadata().getOrDefault("matched", 0) == ctxCap && mxc.output().contains("结果已截断")
                        && (int) mxc.metadata().get("matches") > ctxCap,
                "context>0 时命中上限=" + ctxCap + "，上下文行不占额度 (命中 " + mxc.metadata().get("matched")
                        + " / 输出 " + mxc.metadata().get("matches") + " 行)");

        // 21 smart-case：全小写查询忽略大小写，模型不必写 [Hh]aystack
        ToolOutput sc = reg.execute(Ctx.background(), "s", "s1", dir, "grep",
                "{\"pattern\":\"haystack_mark\"}", List.of(), ALLOW);
        ok(sc.output().contains("notes.txt"), "smart-case: 小写 pattern 命中大写正文");
        ToolOutput sc2 = reg.execute(Ctx.background(), "s", "s2", dir, "grep",
                "{\"pattern\":\"HAYSTACK_MARK_XX\"}", List.of(), ALLOW);
        ok(sc2.output().contains("没有匹配结果"), "含大写时严格匹配（不误伤）");

        // 22 context 越界钳制不报错
        ToolOutput over = reg.execute(Ctx.background(), "s", "s3", dir, "grep",
                "{\"pattern\":\"HAYSTACK_MARK\",\"context\":9999}", List.of(), ALLOW);
        ok(!over.isError(), "context 超上限被钳制而非报错");

        // ===== limit 开放（不做分页：多取无状态，跳过才需要顺序契约）=====
        int max = ToolDefaults.DEF_SEARCH_LIMIT_MAX;
        ToolOutput l200 = reg.execute(Ctx.background(), "s", "L1", dir, "grep",
                "{\"pattern\":\"package\",\"include\":\"*.java\",\"limit\":" + max + "}", List.of(), ALLOW);
        ok((int) l200.metadata().get("matches") == max && (int) l200.metadata().get("limit") == max,
                "grep limit=" + max + " 生效 (返回 " + l200.metadata().get("matches") + ")");

        ToolOutput l1 = reg.execute(Ctx.background(), "s", "L2", dir, "grep",
                "{\"pattern\":\"package\",\"limit\":1}", List.of(), ALLOW);
        ok((int) l1.metadata().get("matches") == 1 && l1.output().contains("结果已截断")
                        && l1.output().contains("调大 limit"),
                "limit=1 只回一条且截断文案给出 limit 出路");

        ToolOutput over2 = reg.execute(Ctx.background(), "s", "L3", dir, "grep",
                "{\"pattern\":\"package\",\"limit\":99999}", List.of(), ALLOW);
        ok((int) over2.metadata().get("limit") == max, "limit 超上限被钳到 " + max);

        ToolOutput zero = reg.execute(Ctx.background(), "s", "L4", dir, "grep",
                "{\"pattern\":\"package\",\"limit\":0}", List.of(), ALLOW);
        ok((int) zero.metadata().get("limit") == ToolDefaults.DEF_SEARCH_GREP_LIMIT,
                "limit<=0 回落默认 " + ToolDefaults.DEF_SEARCH_GREP_LIMIT);

        ToolOutput ctxBig = reg.execute(Ctx.background(), "s", "L5", dir, "grep",
                "{\"pattern\":\"package\",\"context\":2,\"limit\":" + max + "}", List.of(), ALLOW);
        ok((int) ctxBig.metadata().get("limit") == ToolDefaults.DEF_SEARCH_GREP_CONTEXT_LIMIT,
                "context>0 时 limit 被压到 " + ToolDefaults.DEF_SEARCH_GREP_CONTEXT_LIMIT);

        ToolOutput gl = reg.execute(Ctx.background(), "s", "L6", dir, "glob",
                "{\"pattern\":\"**/*.java\",\"limit\":" + max + "}", List.of(), ALLOW);
        ok((int) gl.metadata().get("count") == max && (int) gl.metadata().get("limit") == max,
                "glob limit=" + max + " 生效 (count=" + gl.metadata().get("count") + ")");

        ToolOutput glOver = reg.execute(Ctx.background(), "s", "L7", dir, "glob",
                "{\"pattern\":\"**/*.java\",\"limit\":99999}", List.of(), ALLOW);
        ok((int) glOver.metadata().get("limit") == max, "glob limit 超上限被钳到 " + max);

        // ===== 复检修复项（每条都对应一个实测出来的真 bug）=====
        // 24 锚定 glob 在两引擎必须一致（Java 兜底曾因匹配路径加了前缀目录而全废）
        Files.createDirectories(dir.resolve("src/main/java"));
        Files.writeString(dir.resolve("src/main/java/A.java"), "class A{}\n");
        ToolOutput anch = reg.execute(Ctx.background(), "s", "A1", dir, "glob",
                "{\"pattern\":\"src/**/*.java\"}", List.of(), ALLOW);
        ok(!anch.isError() && anch.output().contains("src/main/java/A.java"),
                "锚定 glob src/**/*.java 命中: " + first(anch.output()));

        // 25 相对 workDir 不得崩（walk 的 relativize 混用相对/绝对会抛 'other' is different type of Path）
        // 相对 workDir 必须相对进程 cwd 可解析，所以夹具建在 cwd 下
        Path relBase = Files.createDirectories(Path.of(System.getProperty("user.dir"), "rv-rel-check"));
        Files.createDirectories(relBase.resolve("sub"));
        Files.writeString(relBase.resolve("sub/B.java"), "class B{}\n");
        Path relWork = Path.of("rv-rel-check");
        ToolRegistry relReg = new ToolRegistry(new Truncate(relBase.resolve(".harness")));
        relReg.register(new GlobTool());
        relReg.register(new GrepTool());
        ToolOutput relOut = relReg.execute(Ctx.background(), "s", "A2", relWork, "glob",
                "{\"pattern\":\"**/*.java\"}", List.of(), ALLOW);
        ok(!relOut.isError() && relOut.output().contains("B.java") && relOut.output().startsWith("/"),
                "相对 workDir 正常且输出绝对路径: " + first(relOut.output()));
        try (var walk = Files.walk(relBase)) {   // Truncate 会在里面建 .harness，需递归清
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(pp -> {
                try { Files.deleteIfExists(pp); } catch (Exception ignore) { }
            });
        }

        // 26 取消必须立刻生效（稀有 pattern 无输出时 readLine 会阻塞，不能等满 watchdog）
        Ctx cancelCtx = Ctx.background();
        Thread stopper = new Thread(() -> {
            try { Thread.sleep(250); } catch (InterruptedException ignore) { }
            cancelCtx.cancel("stop");
        });
        stopper.start();
        long tc = System.nanoTime();
        ToolOutput cancelled = reg.execute(cancelCtx, "s", "A3", home, "glob",
                "{\"pattern\":\"zz-no-such-file-xyz.java\"}", List.of(), ALLOW);
        long msCancel = (System.nanoTime() - tc) / 1_000_000;
        ok(msCancel < 3_000 && cancelled.output().contains("ERR_ABORTED"),
                "取消 " + msCancel + "ms 内返回（修复前 15052ms）");

        // 27 非法 mode 必须报错而非静默回落 content
        ToolOutput badMode = reg.execute(Ctx.background(), "s", "A4", dir, "grep",
                "{\"pattern\":\"class\",\"mode\":\"filez\"}", List.of(), ALLOW);
        ok(badMode.isError() && badMode.output().contains("ERR_BAD_MODE")
                        && badMode.output().contains("no_match_files"),
                "非法 mode 报错并列出合法值");

        // 28 no_match_files 的"空结果"含义是"全都命中"，不能说"没有匹配结果"
        ToolOutput allMatch = reg.execute(Ctx.background(), "s", "A5", dir, "grep",
                "{\"pattern\":\"class\",\"include\":\"A.java\",\"mode\":\"no_match_files\"}",
                List.of(), ALLOW);
        ok(allMatch.output().contains("全都含该模式"), "no_match_files 空结果文案正确: " + first(allMatch.output()));

        // 29 密钥屏蔽：grep 开了 --hidden，但 .env 内容不得进模型上下文（read_file 对 *.env 是 ASK）
        Files.writeString(dir.resolve(".env"), "API_KEY=sk-LEAK-XYZ\n");
        Files.writeString(dir.resolve(".env.local"), "API_KEY=sk-LEAK-XYZ\n");
        Files.writeString(dir.resolve(".env.example"), "API_KEY=sk-PLACEHOLDER\n");
        ToolOutput sec = reg.execute(Ctx.background(), "s", "A6", dir, "grep",
                "{\"pattern\":\"API_KEY\"}", List.of(), ALLOW);
        ok(!sec.output().contains("sk-LEAK-XYZ") && !sec.output().contains(".env.local")
                        && sec.output().contains(".env.example"),
                "密钥文件被屏蔽、模板仍可搜: " + first(sec.output()));

        // 29b 命中全被屏蔽时不能谎报"真没有"，否则模型会放弃找配置
        Path secOnly = Files.createTempDirectory("seconly");
        Files.writeString(secOnly.resolve(".env"), "ONLY_HERE=zzz\n");
        ToolRegistry secReg = new ToolRegistry(new Truncate(secOnly.resolve(".harness")));
        secReg.register(new GrepTool());
        ToolOutput secEmpty = secReg.execute(Ctx.background(), "s", "A7", secOnly, "grep",
                "{\"pattern\":\"ONLY_HERE\"}", List.of(), ALLOW);
        ok(secEmpty.output().contains("屏蔽") && !secEmpty.output().contains("这是真没有")
                        && (int) secEmpty.metadata().get("secretFiltered") == 1,
                "命中全被屏蔽时如实说明: " + first(secEmpty.output()));

        // 30 explore 子代理必须拿到 glob/grep（否则探路者只能退回 bash find，正好撞满超时）
        try {
            var bus = new dev.harnessj.event.EventBus();
            var st = new dev.harnessj.store.InMemorySessionStore();
            st.create("sub-probe", dir.toString(), "mock");
            var mock = new dev.harnessj.llm.MockLlmClient();
            var cfg = new dev.harnessj.engine.EngineConfig("mock",
                    new dev.harnessj.schema.ModelLimit(10_000, 0, 2_500), dir, false, false, 0, 1000, false);
            var eng = new dev.harnessj.engine.AgentEngine(mock, reg, st,
                    new dev.harnessj.permission.DefaultPermissionEngine(dev.harnessj.permission.RuleSet.yolo(), null, null),
                    new dev.harnessj.permission.ApprovalManager(bus), bus, cfg,
                    dev.harnessj.snapshot.SnapshotHook.noop(),
                    new dev.harnessj.context.SummaryCompactor.Llm(mock, st, cfg.limit(), "mock"));
            var m = dev.harnessj.engine.AgentEngine.class.getDeclaredMethod("subRegistry");
            m.setAccessible(true);
            ToolRegistry sub = (ToolRegistry) m.invoke(eng);
            ok(sub.contains("glob") && sub.contains("grep") && sub.contains("read_file") && sub.contains("bash"),
                    "explore 子代理工具集含 glob/grep: " + sub.getAvailableTools().stream()
                            .map(t -> t.name()).sorted().toList());
        } catch (Throwable t) {
            ok(false, "子代理工具集检查异常: " + t);
        }

        // 23 防漂移：description 提到的参数必须真在 schema 里，枚举值必须有解释
        for (BaseTool t : List.of(new GlobTool(), new GrepTool(), new ReadTool(), new BashTool())) {
            try {
                var props = om.readTree(t.definition().inputSchemaJson()).path("properties");
                java.util.List<String> declared = new java.util.ArrayList<>();
                props.fieldNames().forEachRemaining(declared::add);
                String desc = t.definition().description();
                boolean allMentioned = true;
                for (String k : declared) {
                    if (k.equals("path") || k.equals("command") || k.equals("pattern")) continue;
                    if (!desc.contains(k)) allMentioned = false;
                }
                ok(allMentioned, t.name() + " 的每个 schema 参数都在 description 里被解释: " + declared);
                var en = props.path("mode").path("enum");
                if (en.isArray()) {
                    boolean explained = true;
                    for (var v : en) if (!desc.contains(v.asText())) explained = false;
                    ok(explained, "grep 的 mode 枚举每个值都在 description 里有说明");
                }
            } catch (Exception e) {
                ok(false, "防漂移检查异常 " + t.name() + ": " + e.getMessage());
            }
        }

        System.out.println(fail == 0 ? "\nALL PASS" : "\n" + fail + " FAILED");
        if (fail != 0) System.exit(1);
    }

    static String first(String s) {
        String t = s.replace("\n", " | ");
        return t.length() > 90 ? t.substring(0, 90) : t;
    }
}
