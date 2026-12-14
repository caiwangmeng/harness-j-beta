package dev.harnessj.snapshot;

import dev.harnessj.common.SnapshotDefaults;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * git 影子目录快照：`--git-dir` 指数据目录下的独立仓库，`--work-tree` 指真实工作区——
 * 不污染用户仓库即可拥有 checkpoint/undo（YOLO 底气的产品化）。[JC 演进→F-30][OC snapshot/index.ts]
 *
 * <p>track = add -A + write-tree + commit-tree(父链)；revert = diff 目标 commit 与当前，
 * 逐文件 checkout，快照后新增的文件删除。
 */
public final class ShadowGit implements SnapshotHook {

    private static final dev.harnessj.log.Log log = dev.harnessj.log.Logs.get(ShadowGit.class);

    private final Path workTree;
    private final Path dataDir;
    private final Path gitDir;
    private volatile String head;
    private volatile boolean inited;
    private volatile boolean disabled;

    public ShadowGit(Path workDir, Path dataDir) {
        this.workTree = workDir.toAbsolutePath();
        this.dataDir = dataDir.toAbsolutePath();
        String hash = Integer.toHexString(workTree.toString().hashCode());
        this.gitDir = dataDir.resolve(SnapshotDefaults.DEF_SNAPSHOT_SUBDIR).resolve(hash);
    }

    @Override
    public boolean available() {
        if (disabled) return false;
        // 家目录/根级大目录禁止影子快照：git add -A 会全盘扫描阻塞主循环。
        Path home = Path.of(System.getProperty("user.home"));
        if (workTree.equals(home) || workTree.getParent() == null) {
            disabled = true;
            return false;
        }
        try {
            run(SnapshotDefaults.DEF_GIT_PROBE_TIMEOUT_SEC, "git", "--version");
            return Files.isDirectory(workTree);
        } catch (Exception e) {
            log.warn("git 不可用，快照关闭（probe 失败）: {}", e);
            disabled = true;
            return false;
        }
    }

    @Override
    public synchronized String track() {
        if (!available()) return null;
        try {
            ensureInit();
            run(SnapshotDefaults.DEF_GIT_ADD_TIMEOUT_SEC, "git", "add", "-A", "--ignore-errors", "--");
            String tree = run(SnapshotDefaults.DEF_GIT_WRITE_TREE_TIMEOUT_SEC, "git", "write-tree").trim();
            String commit = head == null
                    ? run(SnapshotDefaults.DEF_GIT_COMMIT_TREE_TIMEOUT_SEC, "git", "commit-tree", tree, "-m", SnapshotDefaults.DEF_SNAP_COMMIT_MSG).trim()
                    : run(SnapshotDefaults.DEF_GIT_COMMIT_TREE_TIMEOUT_SEC, "git", "commit-tree", tree, "-p", head, "-m", SnapshotDefaults.DEF_SNAP_COMMIT_MSG).trim();
            head = commit;
            return commit;
        } catch (Exception e) {
            disabled = true; // 一次超时/失败即熔断，避免每轮重复卡主循环
            log.warn(e, "快照 track 失败，本会话快照已熔断（revert 不再可用）workTree={}", workTree);
            return null;
        }
    }

    private void ensureInit() throws Exception {
        if (inited) return;
        Files.createDirectories(gitDir.getParent());
        if (!Files.exists(gitDir.resolve("HEAD"))) {
            runRaw(gitDir.getParent(), "git", "init", "-q", "--bare", gitDir.toString());
            // 大仓友好：若用户仓库存在，objects alternates 指向它以复用对象
            Path userObjects = workTree.resolve(".git/objects");
            if (Files.isDirectory(userObjects)) {
                Path info = gitDir.resolve("objects/info");
                Files.createDirectories(info);
                Files.writeString(info.resolve("alternates"), userObjects.toString() + "\n", StandardCharsets.UTF_8);
            }
        }
        ensureExclude();
        inited = true;
    }

    private void ensureExclude() throws IOException {
        Path info = gitDir.resolve("info");
        Files.createDirectories(info);
        Path exclude = info.resolve("exclude");
        String cur = Files.exists(exclude) ? Files.readString(exclude, StandardCharsets.UTF_8) : "";
        List<String> patterns = new ArrayList<>();
        if (dataDir.startsWith(workTree)) {
            String rel = workTree.relativize(dataDir).toString();
            if (!rel.isEmpty()) patterns.add(rel + "/");
        }
        patterns.add("node_modules/");
        StringBuilder add = new StringBuilder();
        for (String p : patterns) {
            if (!cur.contains(p)) add.append(p).append('\n');
        }
        if (add.length() > 0) {
            String sep = cur.isEmpty() || cur.endsWith("\n") ? "" : "\n";
            Files.writeString(exclude, cur + sep + add, StandardCharsets.UTF_8);
        }
    }

    /**
     * 不带 GIT_DIR/GIT_WORK_TREE 运行（用于 init）。
     */
    private String runRaw(Path cwd, String... cmd) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(cwd.toFile());
        return exec(pb, SnapshotDefaults.DEF_GIT_INIT_TIMEOUT_SEC, cmd);
    }

    /**
     * a→b 的文件级变化（name-status）。
     */
    @Override
    public List<String[]> filesChanged(String fromCommit, String toCommit) {
        try {
            String out = run(SnapshotDefaults.DEF_GIT_DIFF_TIMEOUT_SEC, "git", "diff", "--name-status", fromCommit, toCommit, "--");
            List<String[]> res = new ArrayList<>();
            for (String line : out.split("\n")) {
                if (line.isBlank()) continue;
                String[] f = line.split("\t");
                res.add(new String[]{f[0].substring(0, 1), f.length > 1 ? workTree.resolve(f[f.length - 1]).toString() : ""});
            }
            return res;
        } catch (Exception e) {
            return List.of();
        }
    }

    @Override
    public synchronized void revert(String toCommit) {
        if (toCommit == null || head == null) return;
        try {
            for (String[] ch : filesChanged(toCommit, head)) {
                Path p = Path.of(ch[1]);
                if (ch[0].equals("A")) {
                    Files.deleteIfExists(p);              // 快照之后新增的 → 删
                } else {
                    run(SnapshotDefaults.DEF_GIT_CHECKOUT_TIMEOUT_SEC, "git", "checkout", toCommit, "--", gitRel(p)); // 修改/删除的 → 还原
                }
            }
            head = toCommit;
            log.info("revert 完成 to={}", toCommit);
        } catch (Exception e) {
            // best effort：失败必须可见，否则用户以为已回滚。
            log.error(e, "revert 失败 to={} head={}（可能只回滚了一部分文件）", toCommit, head);
        }
    }

    @Override
    public String contentAt(String commit, Path file) {
        try {
            return run(SnapshotDefaults.DEF_GIT_SHOW_TIMEOUT_SEC, "git", "show", commit + ":" + gitRel(file));
        } catch (Exception e) {
            return null;
        }
    }

    private String gitRel(Path abs) {
        return workTree.relativize(abs).toString();
    }

    private String run(long timeoutSec, String... cmd) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().put("GIT_DIR", gitDir.toString());
        pb.environment().put("GIT_WORK_TREE", workTree.toString());
        return exec(pb, timeoutSec, cmd);
    }

    private String exec(ProcessBuilder pb, long timeoutSec, String... cmd) throws IOException, InterruptedException {
        Path outFile = Files.createTempFile("harness-git-", ".out");
        try {
            pb.redirectErrorStream(true);
            pb.redirectOutput(outFile.toFile());
            Process p = pb.start();
            if (!p.waitFor(timeoutSec, java.util.concurrent.TimeUnit.SECONDS)) {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
                p.waitFor();
                throw new IOException("git timeout: " + String.join(" ", cmd));
            }
            String out = Files.readString(outFile, StandardCharsets.UTF_8);
            if (p.exitValue() != 0) throw new IOException("git fail(" + p.exitValue() + "): " + out);
            return out;
        } finally {
            Files.deleteIfExists(outFile);
        }
    }
}
