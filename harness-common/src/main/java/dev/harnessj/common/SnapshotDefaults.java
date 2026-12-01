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
    /** 快照提交 message。 */
    public static final String DEF_SNAP_COMMIT_MSG = "snap";
    /** 影子仓库子目录名。 */
    public static final String DEF_SNAPSHOT_SUBDIR = "snapshot";

    private SnapshotDefaults() {
    }
}
