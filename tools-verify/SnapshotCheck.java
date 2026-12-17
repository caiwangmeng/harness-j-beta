import dev.harnessj.snapshot.ShadowGit;
import dev.harnessj.snapshot.SnapshotHook;
import dev.harnessj.snapshot.TouchedFiles;

import java.nio.file.*;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 影子快照的离线自检（tools-verify 约定：无框架、main 直跑，便于 CI 与手工复现）。
 * 覆盖这次修掉的三条实测缺陷：
 * ① 快照必须有 ref 锚点，且断链后旧对象能被回收      （原来 525 commit 全悬空、gc 一次清光）
 * ② 换实例（等价进程重启）后 revert 必须真回滚并如实回报（原来静默 return 却打印"已撤销"）
 * ③ revert 只动本会话写过的文件                      （原来 add -A 扫全仓，会删掉其它会话的新文件）
 */
public class SnapshotCheck {
    static int fail = 0;

    static void ok(boolean c, String m) {
        System.out.println((c ? "  PASS " : "  FAIL ") + m);
        if (!c) fail++;
    }

    /** 跑 git（用于独立验证 ref/gc，不走被测类）。 */
    static String git(Path gitDir, String... args) throws Exception {
        String[] cmd = new String[args.length + 2];
        cmd[0] = "git";
        cmd[1] = "--git-dir=" + gitDir;
        System.arraycopy(args, 0, cmd, 2, args.length);
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        p.waitFor(60, java.util.concurrent.TimeUnit.SECONDS);
        return out;
    }

    public static void main(String[] a) throws Exception {
        Path root = Files.createTempDirectory("hsnap");
        Path data = root.resolve("data");
        Files.createDirectories(data.resolve("snapshot"));

        // ================= ① ref 锚点 =================
        Path w1 = root.resolve("w1");
        Files.createDirectories(w1);
        Files.writeString(w1.resolve("a.txt"), "v1");
        ShadowGit g1 = new ShadowGit(w1, data);
        String c1 = g1.track("sX");
        ok(c1 != null, "首轮 track 出 commit（parent 为 null 时不能塞进 ProcessBuilder）: " + head(c1));
        Files.writeString(w1.resolve("a.txt"), "v2");
        String c2 = g1.track("sX");
        ok(c2 != null && !c2.equals(c1), "第二轮产生新快照: " + head(c2));

        Path gd1 = data.resolve("snapshot").resolve(Integer.toHexString(w1.toAbsolutePath().normalize().toString().hashCode()));
        Map<String, String> refs = g1.refsOf("sX");
        ok(refs.containsKey("refs/harness/sX/head"), "head ref 已写入（不再只有内存变量）: " + refs.keySet());
        ok(refs.containsValue(c1) && refs.containsValue(c2), "两轮快照都有 step ref 可达");

        String gcOut = git(gd1, "gc", "--prune=now", "--quiet");
        String show = git(gd1, "show", c1 + ":a.txt").trim();
        ok("v1".equals(show), "gc --prune=now 之后旧快照仍可读（原实现这里必 fatal）: got=" + show
                + (gcOut.isBlank() ? "" : " gc=" + gcOut.trim()));

        // ================= ①b 断链真触发（漏测过一次：stepRefs 恒空导致永不断链）=================
        // 保留阈值可被 -Dharness.snapshot.keep 覆盖，这里压到 3 轮，否则离线要跑 40 轮才测到
        System.setProperty("harness.snapshot.keep", "3");
        Path w1b = root.resolve("w1b");
        Files.createDirectories(w1b);
        ShadowGit g1b = new ShadowGit(w1b, data);
        String old0 = null;
        for (int i = 0; i < 6; i++) {
            Files.writeString(w1b.resolve("a.txt"), "r" + i);
            String c = g1b.track("sK");
            ok(c != null, "断链用例第 " + i + " 轮 track 成功: " + head(c));
            if (i == 1) old0 = c;   // 记下将被断链淘汰的一轮
        }
        Map<String, String> krefs = g1b.refsOf("sK");
        long stepsKept = krefs.keySet().stream().filter(k -> k.contains("/step-")).count();
        ok(stepsKept <= 3, "断链后 step ref 被收敛到阈值内（实际 " + stepsKept + " 个）: " + krefs.keySet());
        // 断链必须真的让旧对象可回收：gc 后那一轮应当读不回来
        Path gd1b = data.resolve("snapshot")
                .resolve(Integer.toHexString(w1b.toAbsolutePath().normalize().toString().hashCode()));
        git(gd1b, "repack", "-a", "-d", "-q");
        git(gd1b, "prune", "--expire=now");
        String probe = git(gd1b, "cat-file", "-e", old0 + "^{commit}");
        ok(!probe.isBlank() || git(gd1b, "rev-parse", "--verify", "--quiet", old0).trim().isEmpty(),
                "断链淘汰的旧快照已不可达（可被回收，不再是无限累积的 281M）");
        System.clearProperty("harness.snapshot.keep");

        // ================= ② 跨进程 revert =================
        Files.writeString(w1.resolve("a.txt"), "AGENT EDITED");
        g1.track("sX");
        ShadowGit restarted = new ShadowGit(w1, data);   // 新实例 = 新 JVM，内存全空
        SnapshotHook.RevertResult r2 = restarted.revert("sX", c1, Set.of(w1.resolve("a.txt").toAbsolutePath().normalize()));
        ok(r2.done(), "跨实例 revert 真执行（不再静默 return）: " + r2.reason());
        ok("v1".equals(Files.readString(w1.resolve("a.txt")).trim()), "文件内容确实回到 c1 版本: "
                + Files.readString(w1.resolve("a.txt")).trim());

        // ================= ③ 白名单防跨会话误删 =================
        Path w2 = root.resolve("w2");
        Files.createDirectories(w2);
        Files.writeString(w2.resolve("mine.txt"), "MINE");
        ShadowGit g2 = new ShadowGit(w2, data);
        String b1 = g2.track("sA");
        Files.writeString(w2.resolve("mine.txt"), "EDITED BY A");     // A 改的
        Files.writeString(w2.resolve("new-by-a.txt"), "NEW BY A");     // A 新建的
        Files.writeString(w2.resolve("other.txt"), "WRITTEN BY B");    // 同期别的会话建的
        SnapshotHook.RevertResult r3 = g2.revert("sA", b1, Set.of(
                w2.resolve("mine.txt").toAbsolutePath().normalize(),
                w2.resolve("new-by-a.txt").toAbsolutePath().normalize()));
        ok(r3.done() && r3.restored() == 1 && r3.deleted() == 1,
                "本会话文件被还原/删除: " + r3.restored() + "/" + r3.deleted() + " skipped=" + r3.skipped());
        ok("MINE".equals(Files.readString(w2.resolve("mine.txt")).trim()), "A 的改动已撤销");
        ok(!Files.exists(w2.resolve("new-by-a.txt")), "A 新建的文件被删（撤销完整）");
        ok(Files.exists(w2.resolve("other.txt")), "B 会话的文件未被牵连（原实现会把它当新增删掉）");

        // ================= ④ 无写操作时如实拒绝，而不是假装成功 =================
        Path w3 = root.resolve("w3");
        Files.createDirectories(w3);
        Files.writeString(w3.resolve("x.txt"), "x");
        ShadowGit g3 = new ShadowGit(w3, data);
        String d1 = g3.track("sE");
        SnapshotHook.RevertResult r4 = g3.revert("sE", d1, Set.of());
        ok(!r4.done() && r4.reason() != null && !r4.reason().isBlank(),
                "空白名单 → done=false 且给出人话原因: " + r4.reason());

        // ================= ⑤ 会话切目录后快照范围必须跟着走 =================
        Path w4 = root.resolve("w4");
        Path w4b = root.resolve("w4b");
        Files.createDirectories(w4);
        Files.createDirectories(w4b);
        ShadowGit base = new ShadowGit(w4, data);
        ok(base.forSession("s", w4) == base, "同工作区复用实例（不重复 init 影子仓）");
        ok(base.forSession("s", w4b) != base, "会话换目录后必须换实例（否则 revert 还原错目录）");
        ok(base.forSession("s", w4b) == base.forSession("s", w4b), "同一目录两次取到同一实例");

        // ================= ⑥ TouchedFiles 从消息还原白名单 =================
        Path w5 = root.resolve("w5");
        Files.createDirectories(w5);
        List<dev.harnessj.schema.Message> msgs = List.of(
                assistantWithCall("edit_file", "{\"path\":\"a.java\",\"old_text\":\"x\",\"new_text\":\"y\"}"),
                assistantWithCall("write_file", "{\"path\":\"sub/b.md\",\"content\":\"z\"}"),
                assistantWithCall("read_file", "{\"path\":\"should-not-count.txt\"}"),
                assistantWithCall("bash", "{\"command\":\"echo hi > c.txt\"}"));
        Set<Path> touched = TouchedFiles.of(msgs, w5);
        ok(touched.contains(w5.resolve("a.java").toAbsolutePath().normalize())
                        && touched.contains(w5.resolve("sub/b.md").toAbsolutePath().normalize()),
                "edit/write 的 path 被收进白名单: " + touched.size() + " 个");
        ok(touched.size() == 2, "read/bash 不算写操作（宁少动不误删）: 实际 " + touched);

        System.out.println(fail == 0 ? "\nSNAPSHOT ALL PASS" : "\n" + fail + " FAILED");
        if (fail != 0) System.exit(1);
    }

    /** Message 是 record，且 assistant(id) 只建空行（真实链路是先落库再补 part），这里直接拼构造器。 */
    static dev.harnessj.schema.Message assistantWithCall(String tool, String args) {
        return new dev.harnessj.schema.Message(dev.harnessj.schema.Ids.next(),
                dev.harnessj.schema.Message.Role.ASSISTANT, null,
                List.of(new dev.harnessj.schema.Part.ToolCallPart("c1", tool, args, null)),
                null, dev.harnessj.schema.Message.FINISH_TOOL_CALLS, false, System.currentTimeMillis());
    }

    static String head(String h) {
        return h == null ? "null" : h.substring(0, Math.min(8, h.length()));
    }
}
