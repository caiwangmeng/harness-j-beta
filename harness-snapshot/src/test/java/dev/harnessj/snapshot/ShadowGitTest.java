package dev.harnessj.snapshot;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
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
        String c1 = sg.track();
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
        String c2 = sg.track();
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
        String commit = sg.track();
        long elapsedSec = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - t0);

        assertNull(commit);
        assertFalse(sg.available());
        assertTrue(elapsedSec >= 19 && elapsedSec < 28, "超时应生效而不是等 git 自然结束: elapsed=" + elapsedSec + "s");
    }
}
