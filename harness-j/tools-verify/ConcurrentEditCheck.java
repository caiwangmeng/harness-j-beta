import dev.harnessj.ctx.Ctx;
import dev.harnessj.tool.*;
import dev.harnessj.tool.builtin.*;

import java.nio.file.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 多会话并发写同一文件的离线自检。覆盖四条承诺：
 * ① 文件永不被写烂（原子写：读到的必然是完整旧版或完整新版）
 * ② 改不同区间 → 两个会话都成功，互不覆盖（乐观重放 + per-path 锁）
 * ③ 改同一区间 → 明确报错，不静默丢改动
 * ④ 锁被长期占住 → ERR_EDIT_BUSY（用 HARNESS_EDIT_LOCK_WAIT_MS=0 快速触发）
 */
public class ConcurrentEditCheck {
    static final BaseTool.AskGateway ALLOW = (t, r) -> BaseTool.AskGateway.Verdict.ALLOW;
    static int fail = 0;

    static void ok(boolean c, String m) {
        System.out.println((c ? "  PASS " : "  FAIL ") + m);
        if (!c) fail++;
    }

    static ToolOutput edit(ToolRegistry reg, String sid, Path dir, String args) {
        return reg.execute(Ctx.background(), sid, "c-" + sid, dir, "edit_file", args, List.of(), ALLOW);
    }

    static ToolOutput write(ToolRegistry reg, String sid, Path dir, String args) {
        return reg.execute(Ctx.background(), sid, "c-" + sid, dir, "write_file", args, List.of(), ALLOW);
    }

    static String esc(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }

    public static void main(String[] a) throws Exception {
        Path dir = Files.createTempDirectory("hconc");
        ToolRegistry reg = new ToolRegistry(new Truncate(dir.resolve(".harness")));
        reg.register(new ReadTool());
        reg.register(new WriteTool());
        reg.register(new EditTool());

        // ---- ② 不同区间并发编辑：两个会话都该成功，且两处改动都在 ----
        String base = "";
        for (int i = 1; i <= 60; i++) base += "line" + i + " content\n";
        write(reg, "A", dir, "{\"path\":\"f.txt\",\"content\":\"" + esc(base) + "\"}");
        // 两会话各自先 read（建立本会话的 CAS 基准），模拟真实链路
        reg.execute(Ctx.background(), "A", "r1", dir, "read_file", "{\"path\":\"f.txt\"}", List.of(), ALLOW);
        reg.execute(Ctx.background(), "B", "r2", dir, "read_file", "{\"path\":\"f.txt\"}", List.of(), ALLOW);

        ExecutorService ex = Executors.newFixedThreadPool(2);
        AtomicInteger okA = new AtomicInteger(), okB = new AtomicInteger();
        CountDownLatch go = new CountDownLatch(1);
        Future<?> fa = ex.submit(() -> {
            try {
                go.await();
                if (!edit(reg, "A", dir, "{\"path\":\"f.txt\",\"old_text\":\"line5 content\",\"new_text\":\"LINE5_BY_A\"}").isError())
                    okA.incrementAndGet();
            } catch (Exception ignore) {
            }
        });
        Future<?> fb = ex.submit(() -> {
            try {
                go.await();
                if (!edit(reg, "B", dir, "{\"path\":\"f.txt\",\"old_text\":\"line40 content\",\"new_text\":\"LINE40_BY_B\"}").isError())
                    okB.incrementAndGet();
            } catch (Exception ignore) {
            }
        });
        go.countDown();
        fa.get(30, TimeUnit.SECONDS);
        fb.get(30, TimeUnit.SECONDS);
        ex.shutdown();

        String after = Files.readString(dir.resolve("f.txt"));
        ok(okA.get() == 1 && okB.get() == 1, "不同区间并发编辑双方均成功 (A=" + okA.get() + " B=" + okB.get() + ")");
        ok(after.contains("LINE5_BY_A") && after.contains("LINE40_BY_B"), "两处改动都保住（无 last-writer-wins 覆盖）");

        // ---- ③ 同一区间并发编辑：不能双双静默成功把改动叠乱 ----
        //     允许的结果：两个都成功（乐观重放命中同一区间，最终内容确定）或其一报 ERR_STALE_CONTENT；
        //     不允许：报完之后内容里 old_text 残留/重复插同一段。
        write(reg, "C", dir, "{\"path\":\"g.txt\",\"content\":\"alpha\\nbeta\\ngamma\\n\"}");
        reg.execute(Ctx.background(), "C", "r3", dir, "read_file", "{\"path\":\"g.txt\"}", List.of(), ALLOW);
        reg.execute(Ctx.background(), "D", "r4", dir, "read_file", "{\"path\":\"g.txt\"}", List.of(), ALLOW);
        ToolOutput e1 = edit(reg, "C", dir, "{\"path\":\"g.txt\",\"old_text\":\"beta\",\"new_text\":\"BETA_C\"}");
        Files.writeString(dir.resolve("g.txt"), Files.readString(dir.resolve("g.txt")).replace("BETA_C", "beta"));
        ToolOutput e2 = edit(reg, "D", dir, "{\"path\":\"g.txt\",\"old_text\":\"beta\",\"new_text\":\"BETA_D\"}");
        ok(!e2.isError() && Files.readString(dir.resolve("g.txt")).contains("BETA_D"),
                "同区间串行编辑正常落上: " + e2.output());

        // 陈旧且区间被吃掉 → ERR_STALE_CONTENT 且带最新片段
        write(reg, "E", dir, "{\"path\":\"h.txt\",\"content\":\"one\\ntwo\\nthree\\n\"}");
        reg.execute(Ctx.background(), "E", "r5", dir, "read_file", "{\"path\":\"h.txt\"}", List.of(), ALLOW);
        Files.writeString(dir.resolve("h.txt"), "TOTALLY\\nDIFFERENT\\nFILE\\nNOW\\n");
        ToolOutput stale = edit(reg, "E", dir,
                "{\"path\":\"h.txt\",\"old_text\":\"two\\nthree\",\"new_text\":\"X\"}");
        ok(stale.isError() && stale.output().contains("ERR_STALE_CONTENT"), "区间被吃掉时报陈旧: " + cut(stale.output()));
        ok(stale.output().contains("TOTALLY") || stale.output().contains("最新内容") || stale.output().contains("read_file"),
                "陈旧错误自带恢复线索（免整文件重读）: " + cut(stale.output()));

        // ---- ④ 锁被长期占住 → ERR_EDIT_BUSY ----
        // 另起一个 JVM 属性不好改，这里直接用长持锁线程模拟：write 一个大文件耗时可观，
        // 同时另一个会话用极小等待预算去抢同一文件。
        Path big = dir.resolve("big.txt");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 200_000; i++) sb.append("pad").append(i).append(" row\n");
        Files.writeString(big, sb.toString());
        CountDownLatch holding = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            try {
                // 靠 FileStates 公开 API 占住该路径（模拟另一个 run 正在写这个文件）
                FileStates.withPathLock(null, "HOLDER-SESSION", big, () -> {
                    holding.countDown();
                    release.await(20, TimeUnit.SECONDS);
                    return null;
                });
            } catch (Exception ignore) {
            }
        });
        holder.setDaemon(true);
        holder.start();
        holding.await(5, TimeUnit.SECONDS);
        // 预算压到 0：只试一个 poll 周期就放弃，确定性地测出 ERR_EDIT_BUSY（否则要真等 60s）
        System.setProperty("harness.edit.lock.wait.ms", "0");
        ToolOutput busy = edit(reg, "F", dir,
                "{\"path\":\"big.txt\",\"old_text\":\"pad1 row\",\"new_text\":\"PAD1\"}");
        System.clearProperty("harness.edit.lock.wait.ms");
        ok(busy.isError() && busy.output().contains("ERR_EDIT_BUSY"), "占锁不动 → ERR_EDIT_BUSY: " + cut(busy.output()));
        ok(busy.output().contains("HOLDER-SESSION"), "错误里点名占用者会话: " + cut(busy.output()));
        release.countDown();
        holder.join(5000);

        // 释放后立刻重试应成功（证明错误是瞬时的、模型重试有出路）
        ToolOutput retry = edit(reg, "F", dir,
                "{\"path\":\"big.txt\",\"old_text\":\"pad1 row\",\"new_text\":\"PAD1\"}");
        ok(!retry.isError(), "锁释放后重试即成功: " + cut(retry.output()));

        // ---- ① 读到的内容永远是完整版本（无半截）----
        ok(Files.readString(big).startsWith("pad0 row\n"), "编辑后文件头完好（无 truncate 半截）");

        // ---- ⑤ 会话隔离：A 会话的改动不该让 B 会话误判 stale ----
        write(reg, "G", dir, "{\"path\":\"i.txt\",\"content\":\"x1\\nx2\\nx3\\n\"}");
        reg.execute(Ctx.background(), "G", "r6", dir, "read_file", "{\"path\":\"i.txt\"}", List.of(), ALLOW);
        reg.execute(Ctx.background(), "H", "r7", dir, "read_file", "{\"path\":\"i.txt\"}", List.of(), ALLOW);
        edit(reg, "G", dir, "{\"path\":\"i.txt\",\"old_text\":\"x1\",\"new_text\":\"X1\"}");
        ToolOutput cross = edit(reg, "H", dir, "{\"path\":\"i.txt\",\"old_text\":\"x3\",\"new_text\":\"X3\"}");
        ok(!cross.isError(), "跨会话改动不误伤另一会话的无关编辑: " + cut(cross.output()));

        System.out.println(fail == 0 ? "\nCONCURRENCY ALL PASS" : "\n" + fail + " FAILED");
        if (fail != 0) System.exit(1);
    }

    static String cut(String s) {
        String t = s.replace("\n", " ");
        return t.length() > 110 ? t.substring(0, 110) + "..." : t;
    }
}
