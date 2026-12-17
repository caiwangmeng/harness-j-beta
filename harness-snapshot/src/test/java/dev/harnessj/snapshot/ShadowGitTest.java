package dev.harnessj.snapshot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ShadowGitTest {

    @TempDir
    Path dir;

    private Path gitDirOf(Path work, Path data) {
        return data.resolve("snapshot").resolve(Integer.toHexString(work.toAbsolutePath().toString().hashCode()));
    }

    private static String git(Path gitDir, String... args) throws Exception {
        String[] cmd = new String[args.length + 2];
        cmd[0] = "git";
        cmd[1] = "--git-dir=" + gitDir;
        System.arraycopy(args, 0, cmd, 2, args.length);
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, p.exitValue(), out);
        return out;
    }

    @Test
    void trackExcludesDataDirAndNodeModules() throws Exception {
        Path work = dir.resolve("work");
        Path data = work.resolve(".harness");
        Files.createDirectories(data.resolve("snapshot"));
        Files.writeString(data.resolve("harness.db"), "db");
        Files.createDirectories(work.resolve("node_modules/pkg"));
        Files.writeString(work.resolve("node_modules/pkg/index.js"), "x");
        Files.writeString(work.resolve("src.txt"), "hello");

        ShadowGit sg = new ShadowGit(work, data);
        String c1 = sg.track("s1");
        assertNotNull(c1);

        Path gitDir = gitDirOf(work, data);
        String exclude = Files.readString(gitDir.resolve("info/exclude"), StandardCharsets.UTF_8);
        assertTrue(exclude.contains(".harness/"));
        assertTrue(exclude.contains("node_modules/"));

        String tracked = git(gitDir, "ls-files");
        assertTrue(tracked.contains("src.txt"));
        assertFalse(tracked.contains(".harness"));
        assertFalse(tracked.contains("node_modules"));

        Files.writeString(work.resolve("src.txt"), "changed");
        String c2 = sg.track("s1");
        assertNotNull(c2);
        assertNotEquals(c1, c2);
        List<String[]> diff = sg.filesChanged(c1, c2);
        assertEquals(1, diff.size());
        assertEquals("M", diff.get(0)[0]);
    }

    @Test
    void hangingGitHitsTimeoutAndCircuitBreaks() throws Exception {
        Path work = dir.resolve("hang");
        Path data = work.resolve(".harness");
        Files.createDirectories(work);
        Path gitDir = gitDirOf(work, data);
        Files.createDirectories(gitDir.getParent());
        Process init = new ProcessBuilder("git", "init", "-q", "--bare", gitDir.toString()).start();
        assertTrue(init.waitFor(30, TimeUnit.SECONDS));
        Files.writeString(gitDir.resolve("config"),
                Files.readString(gitDir.resolve("config"), StandardCharsets.UTF_8)
                        + "[filter \"slowclean\"]\n\tclean = sleep 30\n",
                StandardCharsets.UTF_8);
        Files.writeString(work.resolve(".gitattributes"), "* filter=slowclean\n");
        Files.writeString(work.resolve("a.txt"), "a");

        ShadowGit sg = new ShadowGit(work, data);
        long t0 = System.nanoTime();
        String commit = sg.track("s1");
        long elapsedSec = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - t0);

        assertNull(commit);
        assertFalse(sg.available());
        assertTrue(elapsedSec >= 19 && elapsedSec < 28, "超时应生效而不是等 git 自然结束: elapsed=" + elapsedSec + "s");
    }

    /**
     * 缺陷①：commit-tree 造的快照过去没有任何 ref，git gc 一次就全清光
     * （实测 525 个悬空 commit / 281M）。现在每个快照钉 ref，gc 后必须仍可达。
     */
    @Test
    void snapshotsSurviveGcBecauseRefsAnchorThem() throws Exception {
        Path work = dir.resolve("gc");
        Path data = work.resolve(".harness");
        Files.createDirectories(work);
        Files.writeString(work.resolve("a.txt"), "v1");

        ShadowGit sg = new ShadowGit(work, data);
        String c1 = sg.track("sG");
        assertNotNull(c1);
        Files.writeString(work.resolve("a.txt"), "v2");
        String c2 = sg.track("sG");
        assertNotNull(c2);

        Path gitDir = gitDirOf(work, data);
        // ref 必须落在 refs/harness/<sid>/ 下（不是只有内存 head）
        Map<String, String> refs = sg.refsOf("sG");
        assertTrue(refs.containsKey("refs/harness/sG/head"), "缺 head ref: " + refs.keySet());
        assertTrue(refs.containsValue(c1) && refs.containsValue(c2), "step ref 未指向两轮快照: " + refs);

        git(gitDir, "gc", "--prune=now", "--quiet");
        // gc 后仍可读回（老实现到这里就 fatal: Not a valid object）
        assertEquals("v1", git(gitDir, "show", c1 + ":a.txt").trim(), "gc 后旧快照内容丢失");
        assertEquals("v2", git(gitDir, "show", c2 + ":a.txt").trim(), "gc 后新快照内容丢失");
    }

    /**
     * 缺陷②：head 是内存字段，新进程里为 null → revert 首行 return 什么也没做，
     * 调用方照样打印"已撤销"。现在换实例（等价进程重启）也必须真回滚，并如实返回结果。
     */
    @Test
    void revertWorksOnFreshInstanceAcrossProcessRestart() throws Exception {
        Path work = dir.resolve("restart");
        Path data = work.resolve(".harness");
        Files.createDirectories(work);
        Files.writeString(work.resolve("a.txt"), "ORIGINAL");

        ShadowGit first = new ShadowGit(work, data);
        String c1 = first.track("sR");
        assertNotNull(c1);
        Files.writeString(work.resolve("a.txt"), "AGENT EDITED");
        first.track("sR");

        // 新实例 = 新 JVM：内存里什么都没有，链头只能从 ref 水合
        ShadowGit restarted = new ShadowGit(work, data);
        assertFalse(restarted.refsOf("sR").isEmpty(), "新实例应能从 ref 看到既有快照链: " + restarted.refsOf("sR"));
        SnapshotHook.RevertResult r = restarted.revert("sR", c1, Set.of(work.resolve("a.txt").toAbsolutePath().normalize()));
        assertTrue(r.done(), "跨进程 revert 应成功: " + r.reason());
        assertEquals(1, r.restored(), "应还原 1 个文件: " + r);
        assertEquals("ORIGINAL", Files.readString(work.resolve("a.txt")).trim(), "文件内容未被真正回滚");
    }

    /**
     * 缺陷③：add -A 扫整个 workTree，别的会话刚建的文件会被判成"快照后新增"直接删。
     * 白名单外一律不碰；同时白名单内的本会话新文件仍要能删掉（否则撤销不完整）。
     */
    @Test
    void revertNeverTouchesFilesOutsideSessionWhitelist() throws Exception {
        Path work = dir.resolve("scope");
        Path data = work.resolve(".harness");
        Files.createDirectories(work);
        Files.writeString(work.resolve("mine.txt"), "MINE");

        ShadowGit sg = new ShadowGit(work, data);
        String c1 = sg.track("sA");
        assertNotNull(c1);

        Files.writeString(work.resolve("mine.txt"), "MINE EDITED BY SESSION A");   // A 改的
        Files.writeString(work.resolve("created-by-a.txt"), "NEW BY A");            // A 新建的
        Files.writeString(work.resolve("other.txt"), "BEING WRITTEN BY SESSION B"); // B 同期新建

        Set<Path> whitelist = Set.of(
                work.resolve("mine.txt").toAbsolutePath().normalize(),
                work.resolve("created-by-a.txt").toAbsolutePath().normalize());
        SnapshotHook.RevertResult r = sg.revert("sA", c1, whitelist);

        assertTrue(r.done(), "应执行回滚: " + r.reason());
        assertEquals("MINE", Files.readString(work.resolve("mine.txt")).trim(), "本会话文件应还原");
        assertFalse(Files.exists(work.resolve("created-by-a.txt")), "本会话新建文件应被删除");
        assertTrue(Files.exists(work.resolve("other.txt")), "其它会话的文件绝不能被删（跨会话误删）");
        assertEquals(0, r.deleted() - 1, "只删了本会话那 1 个新文件: " + r);
    }

    /** 会话切过工作目录后，快照必须打在会话实际目录上（原来固定用装配级目录，revert 还原错地方）。 */
    @Test
    void forSessionSwitchesToSessionWorkDir() throws Exception {
        Path assembly = dir.resolve("ass");
        Path other = dir.resolve("other");
        Files.createDirectories(assembly);
        Files.createDirectories(other);
        Path data = assembly.resolve(".harness");
        Files.createDirectories(data.resolve("snapshot"));

        ShadowGit base = new ShadowGit(assembly, data);
        assertEquals(base, base.forSession("s", assembly), "同目录应复用实例");
        SnapshotHook switched = base.forSession("s", other);
        assertFalse(switched == base, "不同工作目录必须换实例，否则快照范围错位");
        assertTrue(switched == base.forSession("s", other), "同一会话目录应复用，别反复 init 影子仓");
    }
}
