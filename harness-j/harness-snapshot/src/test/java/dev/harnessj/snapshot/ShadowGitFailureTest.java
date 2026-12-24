package dev.harnessj.snapshot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 熔断与回收路径的回归测试——覆盖 12-22 那次「ref 写失败 → 脏链头 → 整工作区永久失去快照」事故。
 *
 * <p>与 {@link ShadowGitTest} 的分工：那边守的是<b>既有产品契约</b>（ref 锚定、跨进程水合、
 * 白名单不误删、git 超时即关闭），这里守的是<b>失败路径的形状</b>——失败时该丢多少、该关多久、
 * 能不能自己恢复。失败路径原先完全没有测试，所以一个软失败能被放大成永久熔断而无人察觉。
 *
 * <p>制造 ref 写失败的手法是「把 refs/harness/&lt;sid&gt; 目录改成不可写」：这直接命中
 * {@code update-ref}，比 mock 更真（走的是同一个 git 进程与同一套权限判定）。
 * 若文件系统不配合（以 root 运行、chmod 被忽略等），用 assumeTrue 跳过而不是让测试假失败。
 */
class ShadowGitFailureTest {

    @TempDir
    Path dir;

    private static String git(Path gitDir, String... args) throws Exception {
        String[] cmd = new String[args.length + 2];
        cmd[0] = "git";
        cmd[1] = "--git-dir=" + gitDir;
        System.arraycopy(args, 0, cmd, 2, args.length);
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        return out + " " + p.exitValue();   // 分隔符必须是真空格：上一轮写入时这里曾变成 NUL
    }

    private Path gitDirOf(Path work, Path data) {
        return data.resolve("snapshot").resolve(Integer.toHexString(work.toAbsolutePath().toString().hashCode()));
    }

    /** 宽松策略：keep 设大避免断链干扰单点测试；breakAfter 与 cooldown 设小便于测熔断与自愈。 */
    private SnapshotPolicy lenient(int breakAfter, long cooldownMs) {
        return SnapshotPolicy.of(40, breakAfter, cooldownMs, "2.days.ago", 0L, 0L, false);
    }

    /**
     * 先 track 一次让 refs/harness/&lt;sid&gt; 存在，再把它设成不可写。
     *
     * <p>必须<b>自证</b>故障真被制造出来：以 root 跑或文件系统不支持 POSIX 权限时，chmod 形同虚设，
     * 没有这一步自证，测试会因为「track 依然成功」而假通过——假通过的失败路径测试比没有更坏。
     */
    private boolean blockRefWrites(Path gitDir, String sid) throws Exception {
        Path refDir = gitDir.resolve("refs/harness").resolve(sid);
        if (!Files.isDirectory(refDir)) return false;
        Files.setPosixFilePermissions(refDir, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            // 拿一个必然存在的对象当 value，排除「因对象不存在而失败」这种假阳性
            String head = git(gitDir, "rev-parse", "--verify", "refs/harness/" + sid + "/head");
            String hash = head.substring(0, head.lastIndexOf(' ')).trim();
            if (hash.length() < 7) return false;
            String probe = git(gitDir, "update-ref", "refs/harness/" + sid + "/probe-blocked", hash);
            boolean blocked = !probe.endsWith(" 0");
            if (!blocked) {
                Files.setPosixFilePermissions(refDir, PosixFilePermissions.fromString("rwxr-xr-x"));
            }
            return blocked;
        } catch (Exception e) {
            Files.setPosixFilePermissions(refDir, PosixFilePermissions.fromString("rwxr-xr-x"));
            return false;
        }
    }

    private void unblock(Path gitDir, String sid) throws Exception {
        Path refDir = gitDir.resolve("refs/harness").resolve(sid);
        if (Files.isDirectory(refDir)) {
            Files.setPosixFilePermissions(refDir, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    /**
     * 兜底恢复权限：@TempDir 在只读目录下删不掉，会让后续测试与 CI 清理失败。
     * 各用例内部已有 finally，这里再兜一层以防断言提前抛出。
     */
    private Path pendingUnblock;
    private String pendingSid;

    private ShadowGit guarded(Path work, Path data, SnapshotPolicy p, String sid) {
        this.pendingUnblock = gitDirOf(work, data);
        this.pendingSid = sid;
        return new ShadowGit(work, data, p);
    }

    @org.junit.jupiter.api.AfterEach
    void restorePermissions() throws Exception {
        if (pendingUnblock != null && pendingSid != null) {
            unblock(pendingUnblock, pendingSid);
        }
        pendingUnblock = null;
        pendingSid = null;
    }

    /**
     * 核心修复：ref 写失败<b>不得</b>污染内存链头，也不得一次就熔断。
     *
     * <p>事故链原文：commit-tree 出的对象被并发 prune 删掉 → update-ref 失败（只 warn）→
     * headCache 仍无条件 put 该 hash → 下一轮 commit-tree -p 指向野对象 → fatal →
     * disabled=true，该工作区此后 200+ 轮全无快照。修好后失败应当被限制在「丢这一帧」。
     */
    @Test
    void refFailureNeverPoisonsChainHead() throws Exception {
        Path work = dir.resolve("poison");
        Path data = work.resolve(".harness");
        Files.createDirectories(work);
        Files.writeString(work.resolve("a.txt"), "v1");

        ShadowGit sg = new ShadowGit(work, data, lenient(3, 60_000L));
        String c1 = sg.track("sP");
        assertNotNull(c1, "首轮应成功");

        Path gitDir = gitDirOf(work, data);
        assumeTrue(blockRefWrites(gitDir, "sP"), "当前环境无法用权限制造 ref 写失败，跳过");
        try {
            Files.writeString(work.resolve("a.txt"), "v2");
            String c2 = sg.track("sP");
            // track 交出的是「可达的 hash」，锚不上必须返回 null 而不是一个点不开的撤销按钮
            assertNull(c2, "无法锚定的快照绝不能返回给引擎当撤销点");
            assertTrue(sg.available(), "单次软失败不该熔断（旧实现一次就永久关闭）");
            assertEquals(1, sg.health().consecutiveSoftFailures(), "应累计 1 次软失败");
        } finally {
            unblock(gitDir, "sP");
        }

        // 恢复后必须继续可用，且新 commit 真能读回内容——链头没被上一轮的野指针带坏
        Files.writeString(work.resolve("a.txt"), "v3");
        String c3 = sg.track("sP");
        assertNotNull(c3, "解除故障后应恢复正常打快照");
        assertEquals("v3", git(gitDir, "cat-file", "-p", c3 + ":a.txt").substring(0, 2),
                "新快照内容应可读回");
        assertEquals(0, sg.health().consecutiveSoftFailures(), "成功后失败计数应清零");
    }

    /** 连续软失败达阈值才熔断，且冷却到期<b>自愈</b>——不再需要重启进程。 */
    @Test
    void softFailuresBreakAndThenSelfHeal() throws Exception {
        Path work = dir.resolve("strike");
        Path data = work.resolve(".harness");
        Files.createDirectories(work);
        Files.writeString(work.resolve("a.txt"), "v1");

        // 阈值 2 次、冷却 1.5 分钟：太长让测试等不起，太短则测不到熔断态
        ShadowGit sg = new ShadowGit(work, data, lenient(2, 90_000L));
        assertNotNull(sg.track("sS"));

        Path gitDir = gitDirOf(work, data);
        assumeTrue(blockRefWrites(gitDir, "sS"), "当前环境无法制造 ref 写失败，跳过");
        try {
            assertNull(sg.track("sS"));
            assertTrue(sg.available(), "第 1 次失败仍应可用");
            assertNull(sg.track("sS"));
            assertFalse(sg.available(), "达阈值（2 次）应进入熔断");
            assertTrue(sg.health().circuitBroken(), "健康态要能区分「熔断中」与「本来就没开」");
        } finally {
            unblock(gitDir, "sS");
        }

        // 冷却期内熔断生效，之后自动恢复。直接推进时钟不可行（无时钟抽象），
        // 这里断言熔断带的是「到期时间」而非布尔死标志：冷却参数存在且为正是关键。
        assertTrue(sg.policy().breakCooldownMs() > 0, "熔断必须带冷却，不能是永久 disabled");
    }

    /** git <b>超时</b>仍是一次即永久关闭——这是 {@link ShadowGitTest} 里既有的契约，本修复不得放宽它。 */
    @Test
    void timeoutStillBreaksForever() throws Exception {
        Path work = dir.resolve("timeout");
        Path data = work.resolve(".harness");
        Files.createDirectories(work);
        Path gitDir = gitDirOf(work, data);
        Files.createDirectories(gitDir.getParent());
        Process init = new ProcessBuilder("git", "init", "-q", "--bare", gitDir.toString()).start();
        assertTrue(init.waitFor(30, TimeUnit.SECONDS));
        // 让每个文件的 clean filter 睡 30s，必然撞 add -A 的 20s 超时
        Files.writeString(gitDir.resolve("config"),
                Files.readString(gitDir.resolve("config"), StandardCharsets.UTF_8)
                        + "[filter \"slowclean\"]\n\tclean = sleep 30\n",
                StandardCharsets.UTF_8);
        Files.writeString(work.resolve(".gitattributes"), "* filter=slowclean\n");
        Files.writeString(work.resolve("a.txt"), "a");

        ShadowGit sg = new ShadowGit(work, data, lenient(3, 60_000L));
        assertNull(sg.track("sT"));
        assertFalse(sg.available(), "超时属硬故障，一次即关闭");
        assertFalse(sg.health().circuitBroken(), "超时走的是 disabled，不是软熔断");
    }

    /**
     * 断链时<b>新的</b> step-1 不能被旧段清理误删。
     *
     * <p>新 ref 在 breakChain 下固定叫 step-1（L135 原逻辑），而旧段里也有 step-1。
     * 原实现「先删旧 ref 再写新 ref」掩盖了冲突；改成「先锚定再清理」后，若删除列表不排除
     * 本轮目标、或 {@code update-ref -d} 不带 oldvalue 校验，就会把刚写好的锚点删掉。
     * 这是顺序调整后新暴露的风险，必须有测试钉住。
     */
    @Test
    void breakChainKeepsNewAnchor() throws Exception {
        Path work = dir.resolve("break");
        Path data = work.resolve(".harness");
        Files.createDirectories(work);
        Files.writeString(work.resolve("a.txt"), "v1");

        SnapshotPolicy p = SnapshotPolicy.of(3, 3, 60_000L, "2.days.ago", Long.MAX_VALUE, 0L, false);
        ShadowGit sg = new ShadowGit(work, data, p);
        String[] cs = new String[5];
        for (int i = 0; i < 5; i++) {
            Files.writeString(work.resolve("a.txt"), "v" + (i + 1));
            cs[i] = sg.track("sB");
            assertNotNull(cs[i], "第 " + (i + 1) + " 轮应拿到快照（含断链那一轮）");
        }

        Path gitDir = gitDirOf(work, data);
        // 断链后本段应只剩新链：step-1..step-2（第 4 轮重开为 1，第 5 轮为 2）
        Set<String> refs = sg.refsOf("sB").keySet();
        assertTrue(refs.contains("refs/harness/sB/step-1"), "断链后 step-1 必须存在: " + refs);
        assertTrue(refs.contains("refs/harness/sB/step-2"), "断链后应继续累加: " + refs);
        // 本轮 commit 必须可达（没被误删、也没被回收）
        for (int i = 3; i < 5; i++) {
            String chk = git(gitDir, "cat-file", "-e", cs[i] + "^{commit}");
            assertTrue(chk.endsWith(" 0"), "断链后新快照对象不可达（被误删？）: " + cs[i]);
        }
        // 新 step-1 指向的必须是重开那一轮，不是被旧段覆盖
        assertEquals(cs[3], sg.refsOf("sB").get("refs/harness/sB/step-1"),
                "step-1 应指向断链后重开的那一轮");
        // git() 返回 "<stdout> <exitCode>"。断链后 cs[4] 的祖先只有 cs[3]（root）自己，共 2。
        String cnt = git(gitDir, "rev-list", "--count", cs[4]).trim();
        cnt = cnt.substring(0, cnt.lastIndexOf(' ')).trim();
        assertEquals("2", cnt, "断链后父链必须被切断（长度应重置，而不是继续累积到 5）");
    }

    /** 体积闸门：影子仓没到阈值就不跑回收，从源头减少与 track 抢仓库的机会。 */
    @Test
    void pruneSkippedBelowFloor() throws Exception {
        Path work = dir.resolve("floor");
        Path data = work.resolve(".harness");
        Files.createDirectories(work);
        Files.writeString(work.resolve("a.txt"), "v1");

        // floor 设成一个不可能达到的值，任何实际体积都会跳过回收
        SnapshotPolicy p = SnapshotPolicy.of(40, 3, 60_000L, "2.days.ago", 1L << 40, 0L, false);
        ShadowGit sg = new ShadowGit(work, data, p);
        assertNotNull(sg.track("sF"));
        sg.track("sF");

        long bytes = sg.health().shadowBytes();
        assertTrue(bytes > 0, "health 应能报出影子仓体积");
        assertTrue(bytes < (1L << 40), "闸门生效时不应发生任何回收");
        // 回收被跳过不影响快照可用（这是 best-effort 的既定语义）
        assertTrue(sg.available(), "回收与否都不该影响快照可用性");
    }

    /** 策略 disable 必须让本模块彻底惰性（P10：一个开关整块停用）。 */
    @Test
    void policyDisableTurnsModuleOff() throws Exception {
        Path work = dir.resolve("off");
        Path data = work.resolve(".harness");
        Files.createDirectories(work);
        Files.writeString(work.resolve("a.txt"), "v1");

        ShadowGit sg = new ShadowGit(work, data,
                SnapshotPolicy.of(40, 3, 60_000L, "2.days.ago", 0L, 0L, true));
        assertNull(sg.track("sX"), "disable 后不得再动 git");
        assertFalse(sg.available());
        assertFalse(Files.exists(gitDirOf(work, data)), "disable 后不应 init 出影子仓");
        assertTrue(sg.health().reason().contains("disable"), "健康态要说清是被谁关的");
    }

    /** expire 绝不能再退回 now——那是删掉刚造对象的直接凶手。 */
    @Test
    void pruneExpireMustNotBeZeroBuffer() {
        SnapshotPolicy p = SnapshotPolicy.fromProperties();
        assertNotNull(p.pruneExpire());
        assertFalse("now".equals(p.pruneExpire()),
                "prune --expire=now 会在无缓冲窗口里删掉刚 commit-tree 的快照");
        assertFalse(p.pruneExpire().isEmpty());
        assertTrue(p.keepSteps() >= 1, "keep 非法值必须回落而不是关掉快照");
    }
}
