package dev.harnessj.common;

/**
 * 快照（影子 git）层默认值：各 git 子命令超时。
 */
public final class SnapshotDefaults {

    /** git --version 探测超时（秒）。 */
    public static final long DEF_GIT_PROBE_TIMEOUT_SEC = 3L;
    /** git add -A 超时（秒）。 */
    public static final long DEF_GIT_ADD_TIMEOUT_SEC = 20L;
    /** git write-tree 超时（秒）。 */
    public static final long DEF_GIT_WRITE_TREE_TIMEOUT_SEC = 15L;
    /** git commit-tree 超时（秒）。 */
    public static final long DEF_GIT_COMMIT_TREE_TIMEOUT_SEC = 60L;
    /** git init 超时（秒）。 */
    public static final long DEF_GIT_INIT_TIMEOUT_SEC = 30L;
    /** git diff 超时（秒）。 */
    public static final long DEF_GIT_DIFF_TIMEOUT_SEC = 30L;
    /** git checkout 超时（秒）。 */
    public static final long DEF_GIT_CHECKOUT_TIMEOUT_SEC = 30L;
    /** git show 超时（秒）。 */
    public static final long DEF_GIT_SHOW_TIMEOUT_SEC = 15L;
    /** git update-ref 超时（秒）——ref 是快照长期可达的唯一锚点，必须给它独立且宽松的预算。 */
    public static final long DEF_GIT_UPDATE_REF_TIMEOUT_SEC = 10L;
    /** git rev-parse / for-each-ref / cat-file 超时（秒）。纯读、本地、极快。 */
    public static final long DEF_GIT_REV_PARSE_TIMEOUT_SEC = 5L;
    /**
     * 断链后 {@code git gc --prune=now} 超时（秒）。best-effort：超时只影响磁盘占用，
     * 不影响快照可用性（可达性靠 ref），所以宁可超时也别卡住主循环——
     * 大仓 gc 是真的能跑到分钟级。
     */
    public static final long DEF_GIT_GC_TIMEOUT_SEC = 60L;
    /** 快照提交 message。 */
    public static final String DEF_SNAP_COMMIT_MSG = "snap";
    /** 影子仓库子目录名。 */
    public static final String DEF_SNAPSHOT_SUBDIR = "snapshot";

    // ---- 会话链 ref（快照可达性的唯一锚点，缺了它一次 gc 就全清光）----
    /** 会话链 ref 前缀；完整形如 refs/harness/&lt;会话&gt;/head 与 .../step-&lt;seq&gt;。 */
    public static final String DEF_SNAP_REF_PREFIX = "refs/harness/";
    /** 会话链头 ref 名（head）：revert 据此解析，进程重启后也能水合，不再依赖内存变量。 */
    public static final String DEF_SNAP_REF_HEAD = "head";
    /** 单步快照 ref 前缀（step-）。 */
    public static final String DEF_SNAP_REF_STEP = "step-";
    /** revert 前的安全快照 ref 后缀，让「撤销」本身也可撤销。 */
    public static final String DEF_SNAP_REF_PREREVERT = "pre-revert-";
    /**
     * 每会话保留的快照步数上限。超出的 step ref 会被删掉，且每隔这么多个 track 就
     * 断开一次父链（造 root commit），使旧对象转为不可达、由 git 正常回收。
     * 不断父链的话，head ref 会让全部历史永久可达 —— 实测已堆到 281M/525 commit。
     */
    public static final int DEF_SNAP_KEEP_STEPS = 40;

    private SnapshotDefaults() {
    }
}
