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
        Files.writeString(dir.resolve("notes.txt"), "random text\nHAYSTACK_MARK\n");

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
        Path home = Path.of(System.getProperty("user.home"));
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

        System.out.println(fail == 0 ? "\nALL PASS" : "\n" + fail + " FAILED");
        if (fail != 0) System.exit(1);
    }

    static String first(String s) {
        String t = s.replace("\n", " | ");
        return t.length() > 90 ? t.substring(0, 90) : t;
    }
}
