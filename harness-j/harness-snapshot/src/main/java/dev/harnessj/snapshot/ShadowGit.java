package dev.harnessj.snapshot;

import dev.harnessj.common.RepoPaths;
import dev.harnessj.common.SnapshotDefaults;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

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

    /** health() 回看的告警条数上限——环形保留，不能无限堆（serve 进程活几天，快照告警可能很多）。 */
    private static final int DEF_RECENT_ALERTS = 20;

    /** 同工作区实例工厂。dataDir 固定用装配级（快照统一落在一个地方，按 workTree 哈希分仓）。 */
    public static ShadowGit of(Path workDir, Path dataDir) {
        Path key = workDir.toAbsolutePath().normalize();
        return INSTANCES.computeIfAbsent(key, k -> new ShadowGit(k, dataDir));
    }

    private final Path workTree;
    private final Path dataDir;
    private final Path gitDir;
    private final SnapshotPolicy policy;

    /** 会话 → 该会话链头 commit。冷启动或换进程时从 ref 水合，绝不依赖"上次 track 留下的内存值"。 */
    private final ConcurrentHashMap<String, String> headCache = new ConcurrentHashMap<>();

    private volatile boolean probed;
    private volatile boolean probeOk;
    private volatile boolean inited;
    /** 硬关闭：无 git / 工作区是家目录 / git 超时。一旦置位不再自愈——这是环境不行，等多久都没用。 */
    private volatile boolean disabled;
    /** 软熔断到期时间。到期自动恢复（区别于 {@link #disabled}）——见类注释「熔断分级」。 */
    private volatile long breakUntilMs;
    /** 连续软失败计数：ref 写不进、对象不可达这类。达 {@link SnapshotPolicy#breakAfterSoftFailures()} 才熔断。 */
    private final AtomicInteger softFailures = new AtomicInteger();

    /** track 是否在跑；prune 后台线程据此让路，别和 add/commit-tree 抢同一个 gitDir。 */
    private final AtomicBoolean tracking = new AtomicBoolean();
    /** 上次回收时间，用于退避。 */
    private volatile long lastPruneAtMs;
    /** 告警出口；装配层可整行摘掉（P10）。 */
    private volatile SnapshotAlerts.Sink alertSink = SnapshotAlerts.NOOP;
    /** 有界环形告警，供 health() 回看「快照是什么时候废的」。 */
    private final ArrayDeque<SnapshotAlerts.Alert> recentAlerts = new ArrayDeque<>();

    public ShadowGit(Path workDir, Path dataDir) {
        this(workDir, dataDir, SnapshotPolicy.fromProperties());
    }

    /** 测试/自定义策略入口。policy 为 null 时回落系统属性默认。 */
    public ShadowGit(Path workDir, Path dataDir, SnapshotPolicy policy) {
        this.workTree = workDir.toAbsolutePath().normalize();
        this.dataDir = dataDir.toAbsolutePath();
        String hash = Integer.toHexString(this.workTree.toString().hashCode());
        this.gitDir = this.dataDir.resolve(SnapshotDefaults.DEF_SNAPSHOT_SUBDIR).resolve(hash);
        this.policy = policy == null ? SnapshotPolicy.fromProperties() : policy;
    }

    /**
     * git 可用性。结果缓存——原实现每次 track 都要跑一遍 {@code git --version}，
     * 等于每轮白起一个子进程。
     */
    @Override
    public boolean available() {
        if (disabled || policy.forceOff()) return false;
        // 软熔断：到期自动恢复。12-22 那次事故里，一次竞态就让整个工作区「本进程永久失去快照」，
        // 而 ~/.harness/skills 这类不在用户 git 仓库里的目录并没有第二重退路——永久熔断代价过高。
        long until = breakUntilMs;
        if (until > 0) {
            if (System.currentTimeMillis() < until) return false;
            breakUntilMs = 0;
            softFailures.set(0);
            alert(SnapshotAlerts.Level.INFO, SnapshotAlerts.Kind.RECOVER, null, 0, "软熔断冷却到期，快照能力恢复");
        }
        if (probed) return probeOk;
        // 家目录/根级大目录禁止影子快照：git add -A 会全盘扫描阻塞主循环。
        Path home = Path.of(RepoPaths.home());
        if (workTree.equals(home) || workTree.getParent() == null) {
            disabled = true;
            probeOk = false;
            probed = true;
            alert(SnapshotAlerts.Level.WARN, SnapshotAlerts.Kind.OFF, null, 0,
                    "工作区是家目录或根级，快照已关闭（避免 git add -A 全盘扫描）");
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

    /** 注册告警出口。装配层删掉这一行即可让本模块彻底静默（只留日志）。 */
    @Override
    public void setAlertSink(SnapshotAlerts.Sink sink) {
        this.alertSink = sink == null ? SnapshotAlerts.NOOP : sink;
    }

    /**
     * 发一条告警：先落日志（保证没接总线也可排障），再送 sink。
     * sink 抛异常绝不能连累主流程——快照是附属能力，不是关键路径。
     */
    private void alert(SnapshotAlerts.Level level, SnapshotAlerts.Kind kind,
                       String commit, int step, String detail) {
        SnapshotAlerts.Alert a = SnapshotAlerts.Alert.of(level, kind, workTree.toString(),
                currentSession(), commit, step, detail);
        synchronized (recentAlerts) {
            recentAlerts.addLast(a);
            while (recentAlerts.size() > DEF_RECENT_ALERTS) recentAlerts.removeFirst();
        }
        String msg = "快照[" + kind + "] " + detail;
        if (level == SnapshotAlerts.Level.WARN) log.warn(msg);
        else log.info(msg);
        try {
            alertSink.on(a);
        } catch (Throwable sinkBroke) {
            log.warn("快照告警 sink 异常（已忽略）: {}", sinkBroke.getMessage());
        }
    }

    /** track/revert 都是单会话串行调用，用 ThreadLocal 记当前会话给告警打标签，省掉到处传参。 */
    private static final ThreadLocal<String> CURRENT_SID = new ThreadLocal<>();

    private static String currentSession() {
        return CURRENT_SID.get();
    }

    /** 一次软失败：计数并在达阈值时进入软熔断。超时/无 git 不走这里（那些是硬关闭）。 */
    private void softFail(String what) {
        int n = softFailures.incrementAndGet();
        if (n >= policy.breakAfterSoftFailures()) {
            breakUntilMs = System.currentTimeMillis() + policy.breakCooldownMs();
            alert(SnapshotAlerts.Level.WARN, SnapshotAlerts.Kind.BREAK, null, 0,
                    "连续 " + n + " 次软失败，本工作区快照暂停 "
                            + (policy.breakCooldownMs() / 60_000) + " 分钟（最近一次：" + what + "）");
        }
    }

    @Override
    public String track(String sessionId) {
        if (!available()) return null;
        if (!tracking.compareAndSet(false, true)) {
            // 同一工作区被两个会话并发 track：影子 index 是共享的，并发 add -A 会互相踩。
            // 让路而不是排队——丢一帧快照远比在虚拟线程上阻塞主循环划算。
            alert(SnapshotAlerts.Level.INFO, SnapshotAlerts.Kind.GC_SKIP, null, 0,
                    "另一会话正在打快照，本轮跳过（index 共享，避免并发 add -A）");
            return null;
        }
        String sid = safeSid(sessionId);
        CURRENT_SID.set(sessionId);
        try {
            ensureInit();
            run(SnapshotDefaults.DEF_GIT_ADD_TIMEOUT_SEC, "git", "add", "-A", "--ignore-errors", "--");
            String tree = run(SnapshotDefaults.DEF_GIT_WRITE_TREE_TIMEOUT_SEC, "git", "write-tree").trim();
            List<String> steps = stepRefs(sid);

            // 到量就断链：把本轮做成 root commit 并删掉旧段的全部 step ref。
            // 只删 ref 不省空间——head 的父链仍会让旧对象可达，必须切断 -p 才有东西可回收。
            boolean breakChain = steps.size() >= policy.keepSteps();
            String parent = breakChain ? null : headOf(sid);
            if (parent != null && !parent.isBlank() && !commitExists(parent)) {
                // 缓存里的链头已被回收（进程重启前遗留/别处 gc）——直接拿来当 -p 会 fatal，
                // 而 fatal 会一路走到熔断。这里降级：弃缓存、回读 ref、本轮做 root commit。
                alert(SnapshotAlerts.Level.WARN, SnapshotAlerts.Kind.HYDRATE_FAIL, parent, 0,
                        "缓存链头已不可达，本轮改挂 root 而非报错");
                headCache.remove(sid);
                String fromRef = readRef(headRef(sid));
                parent = (fromRef != null && !fromRef.isBlank() && commitExists(fromRef)) ? fromRef : null;
            }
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

            // 编号取"现有最大序号+1"而不是"数量+1"：万一某个 step ref 被外部删过，
            // 按数量算会撞上仍存在的 ref，静默覆盖掉那一轮的撤销点。
            int seq = breakChain ? 1 : maxStepSeq(steps) + 1;
            String stepRef = refPrefix(sid) + SnapshotDefaults.DEF_SNAP_REF_STEP + seq;

            // ★ 顺序是本处的全部要点：**先锚定新 commit，再删旧 ref，最后才允许回收**。
            // 原来反过来（删 ref → 起 gc → 才 update-ref），于是新造出的 commit 在一段时间里
            // 无 ref 保护，同 gitDir 的并发 prune --expire=now 会把它当垃圾删掉——12-22 的
            // 「update-ref ... nonexistent object」就是这么来的。
            boolean stepOk = updateRef(stepRef, commit);
            boolean headOk = updateRef(headRef(sid), commit);
            // 「可达」的判据是<b>任一</b> ref 锚上了：step ref 与 head ref 只要有一个指向它，
            // gc 就删不掉，这个 commit 当链头是安全的。原来两个 updateRef 都吞异常且之后
            // 无条件写缓存，才是野指针的来源。
            boolean anchored = stepOk || headOk;

            if (anchored) {
                softFailures.set(0);
                headCache.put(sid, commit);
                if (!stepOk) {
                    // 撤销点仍可达（靠 head ref），只是这一步不在 step 序列里，
                    // 后续按 step ref 数步数会少算一轮 —— 报警但不弃帧。
                    alert(SnapshotAlerts.Level.WARN, SnapshotAlerts.Kind.REF_FAIL, commit, seq,
                            "step ref 未写入但 head ref 已锚定，快照仍可达（步数统计可能少 1）");
                }
            } else {
                // 无任何锚点 → 绝不能写进缓存，否则下一轮 commit-tree -p 指向一个随时可能被删的对象
                headCache.remove(sid);
                softFail("两个 ref 均未写入（" + stepRef + "）");
                alert(SnapshotAlerts.Level.WARN, SnapshotAlerts.Kind.RESCUE, commit, seq,
                        "本轮快照未能锚定，已弃帧；链头回退到上一个可信快照，未污染后续轮次");
            }

            if (breakChain) {
                // 清理旧段。必须排除本轮目标 ref：断链时新 ref 固定叫 step-1，而旧段里也有
                // step-1，不排掉就会把刚写好的锚点删掉（先写后删的顺序掩盖了这个坑）。
                // 删除带 oldvalue 乐观校验：值不符（说明那正是本轮新写的）就不动。
                List<String[]> olds = refValues(steps);
                boolean allDeleted = true;
                for (String[] sr : olds) {
                    if (stepRef.equals(sr[0])) continue;
                    if (!deleteRef(sr[0], sr[1])) allDeleted = false;
                }
                if (allDeleted) {
                    log.info("快照链达 {} 步，已断链并清理旧 ref（workTree={}），旧对象转为可回收",
                            policy.keepSteps(), workTree);
                    schedulePrune();
                } else {
                    // 没删干净 → 那些对象仍被 ref 引用；此时跑 prune 也不会省空间，
                    // 反而多一次和 track 抢仓库的机会。跳过本轮回收。
                    alert(SnapshotAlerts.Level.WARN, SnapshotAlerts.Kind.STALE_REFS, commit, seq,
                            "断链时有旧 ref 未删除，本轮跳过回收（只是磁盘晚点释放）");
                }
            }
            // 只有「确实可达」才把 hash 交出去：引擎会把它记进 StepFinish.part，
            // revert 据此定位回滚点。交出不可达的 hash = 给用户一个点不开的撤销按钮。
            return anchored ? commit : null;
        } catch (InterruptedException ie) {
            // 被中断：恢复标记位后返回 null。绝不能掉进下面的 catch(Exception) 被判成熔断——
            // git 没坏，是这一轮被停了。这正是本次要修的「一次偶然 = 永久失去撤销」的又一形态。
            Thread.currentThread().interrupt();
            log.warn("快照 track 被中断，本轮无快照（不影响后续） workTree={}", workTree);
            return null;
        } catch (Exception e) {
            boolean timeout = e.getMessage() != null && e.getMessage().startsWith("git timeout");
            if (timeout) {
                // 硬关闭：git 真卡死/仓库损坏，重试只会每轮再白等 20-60s。
                disabled = true;
                log.warn(e, "快照 track 超时，工作区 {} 的快照已关闭（该目录后续 revert 不再可用）", workTree);
                alert(SnapshotAlerts.Level.WARN, SnapshotAlerts.Kind.OFF, null, 0,
                        "git 命令超时，本工作区快照关闭：" + e.getMessage());
            } else {
                softFail("track 异常：" + e.getMessage());
                log.warn(e, "快照 track 失败，本轮无快照 workTree={}（连续失败达阈值才会熔断）", workTree);
            }
            return null;
        } finally {
            tracking.set(false);
            CURRENT_SID.remove();
        }
    }

    /** gc 是否已有一个在后台跑着（同一工作区最多一个，别越堆越多）。 */
    private final java.util.concurrent.atomic.AtomicBoolean pruning = new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * 断链后回收不可达对象——<b>必须在后台线程</b>：track 跑在每轮循环的主线程上
     * （AgentEngine 流开始前），大仓 {@code git gc} 真能跑到分钟级，同步做就是把整轮卡死。
     *
     * <p>三道闸门把回收频率压到极低（实测影子仓仅 5.1M，本来也没什么可回收）：
     * ① 体积未到 {@link SnapshotPolicy#pruneFloorBytes()} 直接跳过；② 距上次不足
     * {@link SnapshotPolicy#pruneBackoffMs()} 跳过；③ 有 track 在跑就跳过——回收和
     * add/commit-tree 共用同一个 gitDir，撞车正是本次事故的现场。
     *
     * <p>{@code --expire} 必须是<b>正缓冲</b>。原实现是 {@code prune --expire=now}（零缓冲），
     * 而 git 对 loose 对象按 mtime 判定：本轮刚 commit-tree 出来的对象 mtime == now，
     * 只要还没写上 ref 就会被当场删掉。详细设计 §8.2 原本写的就是 {@code gc --prune=7.days}，
     * 是实现偏离了设计。另外 {@code repack -a -d} 自身默认近两周不可达对象会解包保留，
     * 并非杀手，杀手只有那条 expire=now。
     *
     * <p>best-effort 三重保险：快照可达性靠 ref 而不靠 gc（gc 只影响磁盘占用）；
     * 同一工作区只允许一个 gc 在跑；失败/超时只记 warn。
     */
    private void schedulePrune() {
        if (!pruning.compareAndSet(false, true)) return;
        Thread.ofVirtual().name("h-snap-gc").start(() -> {
            try {
                if (tracking.get()) {
                    alert(SnapshotAlerts.Level.INFO, SnapshotAlerts.Kind.GC_SKIP, null, 0,
                            "有快照正在写入，本轮跳过回收（共用同一 gitDir）");
                    return;
                }
                long now = System.currentTimeMillis();
                long since = lastPruneAtMs == 0 ? Long.MAX_VALUE : now - lastPruneAtMs;
                if (since < policy.pruneBackoffMs()) {
                    alert(SnapshotAlerts.Level.INFO, SnapshotAlerts.Kind.GC_SKIP, null, 0,
                            "距上次回收不足 " + (policy.pruneBackoffMs() / 60_000) + " 分钟，跳过");
                    return;
                }
                long bytes = shadowBytes();
                if (bytes >= 0 && bytes < policy.pruneFloorBytes()) {
                    // 量太小不值得 gc：ref 已删，对象转不可达，等攒够体积再一次性回收。
                    alert(SnapshotAlerts.Level.INFO, SnapshotAlerts.Kind.GC_SKIP, null, 0,
                            "影子仓仅 " + (bytes / 1024) + "KiB，低于闸门 "
                                    + (policy.pruneFloorBytes() / (1024 * 1024)) + "MiB，本轮不回收");
                    return;
                }
                run(SnapshotDefaults.DEF_GIT_GC_TIMEOUT_SEC, "git", "repack", "-a", "-d", "-q");
                run(SnapshotDefaults.DEF_GIT_GC_TIMEOUT_SEC, "git", "prune", "--expire=" + policy.pruneExpire());
                lastPruneAtMs = now;
                alert(SnapshotAlerts.Level.INFO, SnapshotAlerts.Kind.GC_DONE, null, 0,
                        "回收完成，当前 " + (shadowBytes() / 1024) + "KiB");
            } catch (Exception soft) {
                // 回收失败只是磁盘晚点释放，绝不能连累快照可用性，更不能熔断。
                log.warn("影子仓回收未完成（不影响快照可用性，仅影响磁盘占用）: {}", soft.getMessage());
                alert(SnapshotAlerts.Level.WARN, SnapshotAlerts.Kind.GC_FAIL, null, 0,
                        "回收未完成（仅影响磁盘占用）: " + soft.getMessage());
            } finally {
                pruning.set(false);
            }
        });
    }

    /** 影子仓占用字节（含松散对象与 pack）。目录不存在返回 -1（无法判定，交给调用方按「不跳过」处理）。 */
    private long shadowBytes() {
        if (!Files.isDirectory(gitDir)) return -1L;
        long[] sum = {0L};
        try (java.util.stream.Stream<Path> walk = Files.walk(gitDir)) {
            walk.filter(Files::isRegularFile).forEach(p -> {
                try {
                    sum[0] += Files.size(p);
                } catch (Exception ignore) {
                    // 单个文件读不到不影响总量估算
                }
            });
        } catch (Exception e) {
            return -1L;
        }
        return sum[0];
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

    /**
     * 写 ref。返回是否成功——原来是 void + 吞异常，调用方（track）随后无条件把 commit 写进
     * 内存链头，于是「ref 没写进去」这个软失败被升级成「下一轮 commit-tree -p 野指针 → fatal →
     * 整工作区永久熔断」。现在成功与否必须让调用方看得见。
     */
    private boolean updateRef(String ref, String commit) {
        try {
            run(SnapshotDefaults.DEF_GIT_UPDATE_REF_TIMEOUT_SEC, "git", "update-ref", ref, commit);
            return true;
        } catch (Exception e) {
            // ref 写不进去 → 该快照无锚点，下次 gc 就没了。必须可见，且不能再被当成链头。
            alert(SnapshotAlerts.Level.WARN, SnapshotAlerts.Kind.REF_FAIL, commit, 0,
                    "update-ref " + ref + " 失败: " + e.getMessage());
            return false;
        }
    }

    /** 删 ref。带 oldvalue 乐观校验，值不符则不删（防止删掉本轮刚写的新锚点）。 */
    private boolean deleteRef(String ref, String expectedOldValue) {
        try {
            if (expectedOldValue == null || expectedOldValue.isBlank()) {
                run(SnapshotDefaults.DEF_GIT_UPDATE_REF_TIMEOUT_SEC, "git", "update-ref", "-d", ref);
            } else {
                run(SnapshotDefaults.DEF_GIT_UPDATE_REF_TIMEOUT_SEC, "git", "update-ref", "-d",
                        ref, expectedOldValue.trim());
            }
            return true;
        } catch (Exception e) {
            // 删失败只是「旧对象还可达、磁盘晚点回收」，不影响新链；但本轮就不该再跑 prune。
            log.warn("delete-ref {} 失败（旧对象暂不可回收）: {}", ref, e.getMessage());
            return false;
        }
    }

    /** 读 ref 指向的 commit（trim 后）；ref 不存在返回空串，读失败返回 null。 */
    private String readRef(String ref) {
        try {
            String out = run(SnapshotDefaults.DEF_GIT_REV_PARSE_TIMEOUT_SEC, "git", "show-ref", "-s", ref);
            return out == null ? "" : out.trim();
        } catch (Exception e) {
            // show-ref 在 ref 不存在时退出码 1，属正常「没有」
            return "";
        }
    }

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

    /**
     * 该会话全部 step ref 的 <b>名字与当前值</b>（值为空表示读不到）。
     *
     * <p>为什么删 ref 前要先把值读出来：{@code update-ref -d <ref> <oldvalue>} 带上期望值，
     * git 才会在"这条 ref 已经不是那个对象"时拒绝删除。断链场景里新 ref 与旧 ref 同名
     * （都可能是 step-1），没有这层校验就会把本轮刚写好的锚点删掉。
     * 原实现 {@code update-ref -d <ref>} 无校验 + 顺序在锚定之前，两个坑叠在一起。
     */
    private List<String[]> refValues(List<String> stepRefs) {
        List<String[]> out = new ArrayList<>();
        for (String ref : stepRefs) {
            out.add(new String[]{ref, readRef(ref)});
        }
        return out;
    }

    /**
     * 本工作区影子仓里所有会话的 step ref 总数。
     *
     * <p>刻意从 ref 实读而不是数内存缓存：进程重启后 {@code headCache} 是空的，
     * 用它统计会把「已有 30 帧」报成 0，自检与排障都会被带偏。
     */
    private List<String> allStepRefs() {
        List<String> out = new ArrayList<>();
        try {
            String res = run(SnapshotDefaults.DEF_GIT_REV_PARSE_TIMEOUT_SEC, "git", "for-each-ref",
                    "--format=%(refname)", SnapshotDefaults.DEF_SNAP_REF_PREFIX);
            String stepMark = "/" + SnapshotDefaults.DEF_SNAP_REF_STEP;
            for (String line : res.split("\n")) {
                String r = line.trim();
                if (!r.isEmpty() && r.contains(stepMark)) out.add(r);
            }
        } catch (Exception e) {
            // 读不到按 0 计：只影响 health 展示，不影响快照本身
        }
        return out;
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

    @Override
    public SnapshotHealth health() {
        boolean avail = available();
        boolean broken = breakUntilMs > 0 && System.currentTimeMillis() < breakUntilMs;
        String why;
        if (policy.forceOff()) why = "-Dharness.snapshot.disable=true";
        else if (disabled) why = "无 git 或工作区不被允许（家目录/根级）或 git 超时";
        else if (broken) why = "连续软失败熔断中，" + ((breakUntilMs - System.currentTimeMillis()) / 1000) + "s 后自动恢复";
        else if (!probed) why = "尚未探测";
        else why = avail ? "可用" : "不可用";
        // 步数从 ref 实读，不靠 headCache——进程重启后缓存是空的，只有 ref 才是真相。
        int steps = allStepRefs().size();
        List<SnapshotAlerts.Alert> recent;
        synchronized (recentAlerts) {
            recent = List.copyOf(recentAlerts);
        }
        return new SnapshotHealth(avail, broken, softFailures.get(), steps,
                Math.max(0L, shadowBytes()), why, recent);
    }

    /** 本模块当前生效策略（装配层打印与自检断言用）。 */
    public SnapshotPolicy policy() {
        return policy;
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
