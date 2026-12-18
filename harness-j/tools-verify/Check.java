import dev.harnessj.ctx.Ctx;
import dev.harnessj.tool.*;
import dev.harnessj.tool.builtin.*;

import java.nio.file.*;
import java.util.List;

public class Check {
    static BaseTool.AskGateway ALLOW = (t, r) -> BaseTool.AskGateway.Verdict.ALLOW;
    static int fail = 0;

    static void ok(boolean c, String m) {
        System.out.println((c ? "  PASS " : "  FAIL ") + m);
        if (!c) fail++;
    }

    public static void main(String[] a) throws Exception {
        Path dir = Files.createTempDirectory("hcheck");
        ToolRegistry reg = new ToolRegistry(new Truncate(dir.resolve(".harness")));
        reg.register(new ReadTool());
        reg.register(new WriteTool());
        reg.register(new EditTool());
        reg.register(new BashTool());

        // write
        reg.execute(Ctx.background(), "s", "c1", dir, "write_file", "{\"path\":\"a.txt\",\"content\":\"line1\\n  line2\\nline3\\n\"}", List.of(), ALLOW);
        ok(Files.exists(dir.resolve("a.txt")), "write_file 创建文件");

        // read (行号前缀)
        ToolOutput r = reg.execute(Ctx.background(), "s", "c2", dir, "read_file", "{\"path\":\"a.txt\"}", List.of(), ALLOW);
        ok(r.output().contains("1: line1") && r.output().contains("2:   line2"), "read_file 带行号");

        // edit L1 精确
        ToolOutput e1 = reg.execute(Ctx.background(), "s", "c3", dir, "edit_file", "{\"path\":\"a.txt\",\"old_text\":\"line1\",\"new_text\":\"LINE1\"}", List.of(), ALLOW);
        ok(Files.readString(dir.resolve("a.txt")).contains("LINE1"), "edit L1 精确: " + e1.output());

        // edit L4 去缩进 (old 无前导空格, 文件有)
        ToolOutput e2 = reg.execute(Ctx.background(), "s", "c4", dir, "edit_file", "{\"path\":\"a.txt\",\"old_text\":\"line2\",\"new_text\":\"LINE2\"}", List.of(), ALLOW);
        ok(Files.readString(dir.resolve("a.txt")).contains("LINE2"), "edit L4 缩进容错: " + e2.output());

        // edit 唯一性: 多处命中报错
        reg.execute(Ctx.background(), "s", "c5", dir, "write_file", "{\"path\":\"d.txt\",\"content\":\"x\\nx\\nx\\n\"}", List.of(), ALLOW);
        ToolOutput e3 = reg.execute(Ctx.background(), "s", "c6", dir, "edit_file", "{\"path\":\"d.txt\",\"old_text\":\"x\",\"new_text\":\"y\"}", List.of(), ALLOW);
        ok(e3.isError() && e3.output().contains("ERR_EDIT_MULTI_MATCH"), "edit 多处命中安全底线: " + e3.output());

        // CAS 陈旧写: 写盘后模拟外部改, 但 FileStates 记录了旧 hash
        reg.execute(Ctx.background(), "s", "c7", dir, "read_file", "{\"path\":\"d.txt\"}", List.of(), ALLOW); // record read
        Files.writeString(dir.resolve("d.txt"), "EXTERNAL CHANGE\n");
        ToolOutput e4 = reg.execute(Ctx.background(), "s", "c8", dir, "edit_file", "{\"path\":\"d.txt\",\"old_text\":\"x\",\"new_text\":\"y\",\"replace_all\":true}", List.of(), ALLOW);
        ok(e4.isError() && e4.output().contains("ERR_STALE_CONTENT"), "edit CAS 防陈旧写: " + e4.output());

        // bash 合并 stdout/stderr + 尾保留
        ToolOutput b = reg.execute(Ctx.background(), "s", "c9", dir, "bash", "{\"command\":\"echo hi; echo err 1>&2\"}", List.of(), ALLOW);
        ok(b.output().contains("hi") && b.output().contains("err"), "bash 合并输出: " + b.output());

        // unknown tool → isError 不抛出
        ToolOutput u = reg.execute(Ctx.background(), "s", "c10", dir, "no_such", "{}", List.of(), ALLOW);
        ok(u.isError() && u.output().contains("未知工具"), "未知工具兜底: " + u.output());

        System.out.println(fail == 0 ? "\nALL PASS" : "\n" + fail + " FAILED");
        System.exit(fail == 0 ? 0 : 1);
    }
}
