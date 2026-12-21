package dev.harnessj.snapshot;

import dev.harnessj.common.RepoPaths;
import dev.harnessj.common.SnapshotDefaults;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * git 影子目录快照：`--git-dir` 指数据目录下的独立仓库，`--work-tree` 指真实工作区——
 * 不污染用户仓库即可拥有 checkpoint/undo（YOLO 底气的产品化）。[JC 演进→F-30][OC snapshot/index.ts]
 *
 * <p>track = add -A + write-tree + commit-tree(父链) + <b>update-ref</b>；
 * revert = 先给当前态补一帧快照，再 diff 两个 commit，逐文件 checkout／删除。
 *
 * <p>相对早期实现修掉的三个实测缺陷：
 * <ol>
 *   <li><b>快照曾是悬空对象</b>：commit-tree 造的 commit 只存进内存 {@code head}，从不写 ref。
 *       一次 {@code git gc --prune=now} 就把全部快照清光（实测 525 个 commit 全不可达、
 *       目录堆到 281M）。现在每个快照都有 {@code refs/harness/<sid>/step-<n>} 锚点，
 *       并且每满 {@link SnapshotDefaults#DEF_SNAP_KEEP_STEPS} 轮<b>断开父链</b>——
 *       只删 ref 不省空间（父链会让旧对象持续可达），必须造 root commit 才能回收。</li>
 *   <li><b>跨进程 revert 静默假成功</b>：{@code head} 是内存字段，新进程里为 null，
 *       revert 首行 return 什么也没做，调用方却打印"已撤销"。现在 head 从 ref 水合，
 *       且 revert 返回 boolean，由调用方决定措辞。</li>
 *   <li><b>A 会话 revert 删掉 B 会话的文件</b>：add -A 扫整个 workTree，别的会话刚建的文件
 *       会被判成"快照后新增"直接删除。现在 revert 接受路径白名单（本会话写过的文件），
 *       名单外的新增文件一律不碰。</li>
 * </ol>
 *
 * <p>另有两处性能修正：probe 结果缓存（原来每次 track 都起一个 {@code git --version} 子进程），
 * 以及熔断范围收敛到<b>单个工作区的实例</b>（原来一个 final 字段全进程共用，一个目录超时
 * 就让所有会话永久失去快照，而日志还写着"本会话"）。
 */
public final class ShadowGit implements SnapshotHook {

    private static final dev.harnessj.log.Log log = dev.harnessj.log.Logs.get(ShadowGit.class);

    /** 按工作区复用实例：同一目录共享 init/index/熔断状态，不同目录互不牵连。 */
    private static final ConcurrentHashMap<Path, ShadowGit> INSTANCES = new ConcurrentHashMap<>();

    /** 同工作区实例工厂。dataDir 固定用装配级（快照统一落在一个地方，按 workTree 哈希分仓）。 */
    public static ShadowGit of(Path workDir, Path dataDir) {
        Path key = workDir.toAbsolutePath().normalize();
        return INSTANCES.computeIfAbsent(key, k -> new ShadowGit(k, dataDir));
    }

    private final Path workTree;
    private final Path dataDir;
    private final Path gitDir;

    /** 会话 → 该会话链头 commit。冷启动或换进程时从 ref 水合，绝不依赖"上次 track 留下的内存值"。 */
    private final ConcurrentHashMap<String, String> headCache = new ConcurrentHashMap<>();

    private volatile boolean probed;
    private volatile boolean probeOk;
    private volatile boolean inited;
    private volatile boolean disabled;

    public ShadowGit(Path workDir, Path dataDir) {
        this.workTree = workDir.toAbsolutePath().normalize();
        this.dataDir = dataDir.toAbsolutePath();
        String hash = Integer.toHexString(this.workTree.toString().hashCode());
        this.gitDir = this.dataDir.resolve(SnapshotDefaults.DEF_SNAPSHOT_SUBDIR).resolve(hash);
    }

    /**
     * git 可用性。结果缓存——原实现每次 track 都要跑一遍 {@code git --version}，
     * 等于每轮白起一个子进程。
     */
    @Override
    public boolean available() {
        if (disabled) return false;
        if (probed) return probeOk;
        // 家目录/根级大目录禁止影子快照：git add -A 会全盘扫描阻塞主循环。
        Path home = Path.of(RepoPaths.home());
        if (workTree.equals(home) || workTree.getParent() == null) {
            disabled = true;
            probeOk = false;
            probed = true;
            return false;
        }
        try {
            run(SnapshotDefaults.DEF_GIT_PROBE_TIMEOUT_SEC, "git", "--version");
            probeOk = Files.isDirectory(workTree);
        } catch (Exception e) {
            log.warn("git 不可用，快照关闭（probe 失败）: {}", e);
            probeOk = false;
            disabled = true;
        }
        probed = true;
        return probeOk;
    }

    @Override
    public String track(String sessionId) {
        if (!available()) return null;
        try {
            ensureInit();
            run(SnapshotDefaults.DEF_GIT_ADD_TIMEOUT_SEC, "git", "add", "-A", "--ignore-errors", "--");
            String tree = run(SnapshotDefaults.DEF_GIT_WRITE_TREE_TIMEOUT_SEC, "git", "write-tree").trim();
            String sid = safeSid(sessionId);
            List<String> steps = stepRefs(sid);

            // 到量就断链：把本轮做成 root commit 并删掉旧段的全部 step ref。
            // 只删 ref 不省空间——head 的父链仍会让旧对象可达，必须切断 -p 才有东西可回收。
            boolean breakChain = steps.size() >= keepSteps();
            String parent = breakChain ? null : headOf(sid);
            // 首轮 parent 也是 null：绝不能把 null 塞进 ProcessBuilder（会抛 NPE 被外层
            // catch 成熔断，实测过一次——所有快照瞬间全废）
            List<String> ct = new ArrayList<>(List.of("git", "commit-tree", tree));
            if (parent != null && !parent.isBlank()) {
                ct.add("-p");
                ct.add(parent);
            }
            ct.add("-m");
            ct.add(SnapshotDefaults.DEF_SNAP_COMMIT_MSG);
            String commit = run(SnapshotDefaults.DEF_GIT_COMMIT_TREE_TIMEOUT_SEC,
                    ct.toArray(new String[0])).trim();
            if (breakChain) {
                for (String r : steps) run(SnapshotDefaults.DEF_GIT_UPDATE_REF_TIMEOUT_SEC, "git", "update-ref", "-d", r);
                log.info("快照链达 {} 步，已断链并清理旧 ref（workTree={}），旧对象转为可回收",
                        keepSteps(), workTree);
                schedulePrune();
            }
            // 编号取"现有最大序号+1"而不是"数量+1"：万一某个 step ref 被外部删过，
            // 按数量算会撞上仍存在的 ref，静默覆盖掉那一轮的撤销点。
            updateRef(refPrefix(sid) + SnapshotDefaults.DEF_SNAP_REF_STEP
                    + (breakChain ? 1 : maxStepSeq(steps) + 1), commit);
            updateRef(headRef(sid), commit);
            headCache.put(sid, commit);
            return commit;
        } catch (Exception e) {
            // 熔断范围＝本工作区实例，不再是全进程；其它目录的会话不受牵连
            disabled = true;
            log.warn(e, "快照 track 失败，工作区 {} 的快照已熔断（该目录后续 revert 不再可用）", workTree);
            return null;
        }
    }

    /** gc 是否已有一个在后台跑着（同一工作区最多一个，别越堆越多）。 */
    private final java.util.concurrent.atomic.AtomicBoolean pruning = new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * 断链后回收不可达对象——<b>必须在后台线程</b>：track 跑在每轮循环的主线程上
     * （AgentEngine 流开始前），大仓 {@code git gc} 真能跑到分钟级，同步做就是把整轮卡死。
     *
     * <p>best-effort 三重保险：快照可达性靠 ref 而不靠 gc（gc 只影响磁盘占用）；
     * 同一工作区只允许一个 gc 在跑；失败/超时只记 warn。
     */
    private void schedulePrune() {
        if (!pruning.compareAndSet(false, true)) return;
        Thread.ofVirtual().name("h-snap-gc").start(() -> {
            try {
                run(SnapshotDefaults.DEF_GIT_GC_TIMEOUT_SEC, "git", "repack", "-a", "-d", "-q");
                run(SnapshotDefaults.DEF_GIT_GC_TIMEOUT_SEC, "git", "prune", "--expire=now");
            } catch (Exception soft) {
                log.warn("影子仓回收未完成（不影响快照可用性，仅影响磁盘占用）: {}", soft.getMessage());
            } finally {
                pruning.set(false);
            }
        });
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

    /**
     * 回滚到 {@code toCommit}，只动白名单内的文件。
     *
     * <p>为什么要"先补一帧当前快照"：{@code git diff <commit>} 是 commit vs 工作树，
     * <b>不包含未跟踪文件</b>——agent 新建的文件根本不会出现在结果里，也就永远删不掉
     * （实测：diff 只列出 M a.txt，快照后新建的脏文件没出现）。所以先 track 把当前态
     * （含新文件）灌进一个 commit，再 diff 两个 commit，才能算出完整的 A/M/D。
     *
     * <p>拒绝执行的每种情形都带 reason 返回（原实现静默 return void，CLI 照样打印"已撤销"）。
     */
    @Override
    public RevertResult revert(String sessionId, String toCommit, Set<Path> onlyPaths) {
        if (toCommit == null || toCommit.isBlank()) {
            log.warn("revert 取消：目标快照为空");
            return RevertResult.refused("目标快照为空");
        }
        if (!available()) {
            log.warn("revert 取消：该工作区的快照能力不可用 workTree={}", workTree);
            return RevertResult.refused("该工作区快照不可用（无 git、已熔断、或工作区是家目录）");
        }
        String sid = safeSid(sessionId);
        String current = track(sessionId);
        if (current == null) current = headOf(sid);
        if (current == null) {
            log.warn("revert 取消：该会话没有可用快照链 sid={}（多半是进程重启且旧 ref 缺失）", sid);
            return RevertResult.refused("该会话在影子仓里没有快照链，无法定位回滚起点");
        }
        if (!commitExists(toCommit)) {
            log.warn("revert 取消：目标快照对象已不可达 to={}（可能被 gc 清理或属于其它工作区）",
                    dev.harnessj.log.Redaction.truncate(toCommit, 16));
            return RevertResult.refused("目标快照对象已不在影子仓中（可能被回收，或该 hash 属于另一个工作区）");
        }
        // 先判"没东西可撤"：白名单为空集时 diff 再大也一个文件都不会动，
        // 这条必须排在「已是该快照」之前，否则会把"无授权"误报成"本来就一致"。
        if (onlyPaths != null && onlyPaths.isEmpty()) {
            log.info("revert 无需动作：该会话没有可撤销的写操作记录 sid={}", sid);
            return new RevertResult(false, 0, 0, 0, "该会话没有通过 edit_file/write_file 改过文件，无内容可撤销");
        }
        if (current.equals(toCommit)) {
            log.info("revert 无需动作：当前已是该快照 {}", toCommit.substring(0, Math.min(8, toCommit.length())));
            updateRef(headRef(sid), toCommit);
            return new RevertResult(true, 0, 0, 0, "工作区已处于该快照，无需回滚");
        }
        // 撤销本身也该可撤销：把回滚前状态钉在独立 ref 上，不受后续断链影响
        updateRef(refPrefix(sid) + SnapshotDefaults.DEF_SNAP_REF_PREREVERT + System.nanoTime(), current);
        int restored = 0, deleted = 0, skipped = 0;
        try {
            for (String[] ch : filesChanged(toCommit, current)) {
                if (ch[1].isEmpty()) continue;
                Path p = Path.of(ch[1]).toAbsolutePath().normalize();
                if (onlyPaths != null && !onlyPaths.contains(p)) {
                    skipped++;   // 别的会话/外部动的文件：不碰，这正是跨会话误删的防线
                    continue;
                }
                try {
                    if (ch[0].equals("A")) {
                        Files.deleteIfExists(p);
                        deleted++;
                    } else {
                        run(SnapshotDefaults.DEF_GIT_CHECKOUT_TIMEOUT_SEC, "git", "checkout", toCommit, "--",
                                workTree.relativize(p).toString());
                        restored++;
                    }
                } catch (Exception one) {
                    // 单文件失败不中断：rename/权限等边缘情况留痕即可，其余照常还原
                    log.warn("revert 跳过文件 {}（{}）: {}", p, ch[0], one.getMessage());
                    skipped++;
                }
            }
            updateRef(headRef(sid), toCommit);
            headCache.put(sid, toCommit);
            log.info("revert 完成 to={} 还原={} 删除={} 未动={} sid={}",
                    toCommit.substring(0, Math.min(8, toCommit.length())), restored, deleted, skipped, sid);
            String why = restored + deleted == 0
                    ? (skipped > 0 ? "差异文件都不在本会话写入名单内，为避免误删其它会话成果而未动（"
                            + skipped + " 个）" : "该快照与当前工作区没有差异")
                    : null;
            return new RevertResult(restored + deleted > 0, restored, deleted, skipped, why);
        } catch (Exception e) {
            log.error(e, "revert 失败 to={} head={}（可能只回滚了一部分文件）", toCommit, current);
            return new RevertResult(false, restored, deleted, skipped, "回滚中断：" + e.getMessage());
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

    /**
     * 会话工作目录可能与装配级不同（页面 /api/workdir 可反复切）。这里按会话实际目录取实例，
     * 保证「快照打在哪」== 「工具真正写文件在哪」——原实现两者错位，revert 还原的是错的目录。
     */
    @Override
    public SnapshotHook forSession(String sessionId, Path workDir) {
        if (workDir == null) return this;
        Path wd = workDir.toAbsolutePath().normalize();
        return wd.equals(workTree) ? this : of(wd, dataDir);
    }

    // ==================== ref 工具 ====================

    /** 会话 id 会直接拼进 ref 名，必须滤掉 / 空格 .. 等能改写别的 ref 的字符。 */
    private static String safeSid(String sid) {
        if (sid == null || sid.isBlank()) return "-";
        StringBuilder sb = new StringBuilder(sid.length());
        for (int i = 0; i < sid.length() && sb.length() < 64; i++) {
            char c = sid.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.';
            sb.append(ok ? c : '_');
        }
        return sb.toString();
    }

    private static String refPrefix(String sid) {
        return SnapshotDefaults.DEF_SNAP_REF_PREFIX + sid + "/";
    }

    private static String headRef(String sid) {
        return refPrefix(sid) + SnapshotDefaults.DEF_SNAP_REF_HEAD;
    }

    private void updateRef(String ref, String commit) {
        try {
            run(SnapshotDefaults.DEF_GIT_UPDATE_REF_TIMEOUT_SEC, "git", "update-ref", ref, commit);
        } catch (Exception e) {
            // ref 写不进去 → 该快照下次 gc 就没了，必须可见而不是静默
            log.warn("update-ref {} 失败，该快照可能不可长期保留: {}", ref, e.getMessage());
        }
    }

    /** 该会话链头：内存缓存 → ref → null。注意不能靠 step ref 排序取最新（step-10 字典序在 step-2 前）。 */
    private String headOf(String sid) {
        String cached = headCache.get(sid);
        if (cached != null) return cached;
        try {
            String out = run(SnapshotDefaults.DEF_GIT_REV_PARSE_TIMEOUT_SEC, "git", "rev-parse", "--verify",
                    "--quiet", headRef(sid)).trim();
            if (!out.isEmpty()) {
                headCache.put(sid, out);
                return out;
            }
        } catch (Exception none) {
            // 没有该 ref（首次/别的机器）→ 无链头，正常
        }
        return null;
    }

    /**
     * 每会话保留的快照步数。{@code -Dharness.snapshot.keep} 可覆盖（自检用它把 40 轮压到几轮，
     * 否则"断链是否真触发"这种关键路径在离线测试里根本跑不到）。非法值回落默认。
     */
    private static int keepSteps() {
        String v = System.getProperty("harness.snapshot.keep");
        if (v != null && !v.isBlank()) {
            try {
                int n = Integer.parseInt(v.trim());
                if (n >= 1) return n;
            } catch (NumberFormatException ignore) {
                // 回落默认，不让排障参数把快照关掉
            }
        }
        return SnapshotDefaults.DEF_SNAP_KEEP_STEPS;
    }

    /**
     * 当前保留的 step ref（数量即"本段已 track 轮次"，也是断链判据与编号依据）。
     *
     * <p>刻意不按 {@code .../step-} 前缀让 git 过滤：for-each-ref 的字面量匹配要求前缀后
     * 紧跟 '/' 或结尾，模式 {@code refs/harness/sX/step-} 匹配不到 {@code step-1}
     * （实测踩到：stepRefs 恒空 → 每轮都写 step-1 互相覆盖 → 断链永不触发，
     * 父链无限增长，281M 膨胀等于没修）。这里列整段再在 Java 侧过滤，语义不依赖 git 实现。
     */
    private List<String> stepRefs(String sid) {
        List<String> out = new ArrayList<>();
        try {
            String res = run(SnapshotDefaults.DEF_GIT_REV_PARSE_TIMEOUT_SEC, "git", "for-each-ref",
                    "--format=%(refname)", refPrefix(sid));
            String stepMark = "/" + SnapshotDefaults.DEF_SNAP_REF_STEP;
            for (String line : res.split("\n")) {
                String r = line.trim();
                if (!r.isEmpty() && r.contains(stepMark)) out.add(r);
            }
        } catch (Exception e) {
            // 读不到就按"无历史"处理：最坏是多保留/少保留几轮，不会误删仍被 head 引用的对象
        }
        return out;
    }

    /** 本段最大 step 序号（决定下一个编号）。取不到按 0。 */
    private int maxStepSeq(List<String> refs) {
        int max = 0;
        for (String r : refs) {
            int i = r.lastIndexOf(SnapshotDefaults.DEF_SNAP_REF_STEP);
            if (i < 0) continue;
            try {
                max = Math.max(max, Integer.parseInt(r.substring(i + SnapshotDefaults.DEF_SNAP_REF_STEP.length())));
            } catch (NumberFormatException ignore) {
                // pre-revert 等非纯数字后缀不参与编号
            }
        }
        return max;
    }

    private boolean commitExists(String commit) {
        try {
            run(SnapshotDefaults.DEF_GIT_REV_PARSE_TIMEOUT_SEC, "git", "cat-file", "-e", commit + "^{commit}");
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private String gitRel(Path abs) {
        return workTree.relativize(abs).toString();
    }

    private String run(long timeoutSec, String... cmd) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().put("GIT_DIR", gitDir.toString());
        pb.environment().put("GIT_WORK_TREE", workTree.toString());
        // 影子仓绝不读写用户仓库的 index/HEAD，即使父进程曾 export 过 GIT_*
        pb.environment().put("GIT_INDEX_FILE", gitDir.resolve("index").toString());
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

    /**
     * 列出某会话的全部快照 ref（refname → objectname）。
     *
     * <p>公开它是有意为之：这是回答"这个会话到底有哪些可撤销点、ref 有没有被 gc 掉"
     * 的唯一现场证据，排障与自检都要用（原实现只有内存 head，外部完全无从查看）。
     */
    public Map<String, String> refsOf(String sessionId) {
        Map<String, String> m = new java.util.LinkedHashMap<>();
        try {
            String res = run(SnapshotDefaults.DEF_GIT_REV_PARSE_TIMEOUT_SEC, "git", "for-each-ref",
                    "--format=%(refname) %(objectname)", refPrefix(safeSid(sessionId)));
            for (String line : res.split("\n")) {
                if (line.isBlank()) continue;
                int sp = line.indexOf(' ');
                if (sp > 0) m.put(line.substring(0, sp), line.substring(sp + 1));
            }
        } catch (Exception e) {
            // 读不到当空
        }
        return m;
    }
}
