package dev.harnessj.snapshot;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/**
 * 引擎的快照钩子：track 在每轮循环开始前调用，返回 commit 记入 StepFinish part。
 *
 * <p>接口带 sessionId 是刻意的（原签名 {@code track()} / {@code revert(String)} 无会话参数，
 * 导致三件事）：
 * <ul>
 *   <li>父链头只能存在进程内存的一个 {@code head} 字段里 —— 新进程里 revert 直接空转，
 *       却照样打印"已撤销"（实测）；现在从 {@code refs/harness/<sid>/head} 水合。</li>
 *   <li>快照范围是整个 workTree，A 会话 revert 会把 B 会话刚建的文件当"快照后新增"删掉；
 *       现在 revert 只动 {@code onlyPaths} 授权过的文件。</li>
 *   <li>会话切换工作目录后，快照仍打在装配级目录上（与工具实际写入的目录不是一个）；
 *       现在按会话取实例（{@link #forSession}）。</li>
 * </ul>
 */
public interface SnapshotHook {

    static SnapshotHook noop() {
        return new SnapshotHook() {
            @Override
            public boolean available() {
                return false;
            }

            @Override
            public String track(String sessionId) {
                return null;
            }

            @Override
            public List<String[]> filesChanged(String a, String b) {
                return List.of();
            }

            @Override
            public RevertResult revert(String sessionId, String to, Set<Path> onlyPaths) {
                return RevertResult.refused("快照能力未启用（--no-snapshot 或无 git）");
            }

            @Override
            public String contentAt(String c, Path f) {
                return null;
            }
        };
    }

    boolean available();

    /** 本轮开始前的快照；返回 commit（无快照能力返回 null）。 */
    String track(String sessionId);

    List<String[]> filesChanged(String fromCommit, String toCommit);

    /**
     * 回滚到 {@code toCommit}。
     *
     * @param sessionId  决定用哪条会话链（{@code refs/harness/<sid>/head}）
     * @param toCommit   目标快照
     * @param onlyPaths  允许改动的文件白名单（通常是本会话写过的文件）；
     *                   传 null 表示不设限（显式 CLI 撤销整仓），传空集表示无处可撤
     */
    RevertResult revert(String sessionId, String toCommit, Set<Path> onlyPaths);

    /**
     * 回滚结果。必须结构化而不是 boolean：调用方得能说清"还原了几个、删了几个、
     * 几个因不属于本会话而没动"——原实现返回 void 且 {@code head == null} 时静默 return，
     * CLI 照样打印"已撤销"（实测假成功）。
     *
     * @param done     是否真的执行了回滚
     * @param restored 还原（checkout）的文件数
     * @param deleted  删除（快照后新增）的文件数
     * @param skipped  被白名单挡下或单文件失败而未动的数量
     * @param reason   done=false 时给用户的说明
     */
    record RevertResult(boolean done, int restored, int deleted, int skipped, String reason) {

        public static RevertResult refused(String why) {
            return new RevertResult(false, 0, 0, 0, why);
        }

        public int changed() {
            return restored + deleted;
        }
    }

    String contentAt(String commit, Path file);

    /**
     * 取该会话应使用的快照实例。默认忽略差异返回自身（noop 与单工作区场景无感）；
     * {@link ShadowGit} 会在会话工作目录与自身不同时按目录另建实例，
     * 保证「快照打的目录」== 「工具真正写文件的目录」。
     */
    default SnapshotHook forSession(String sessionId, Path workDir) {
        return this;
    }

    /**
     * 注册告警出口。default 空实现——{@code noop()} 与任何已有实现类都无需改动，
     * 因此这条扩展不破坏 {@link SnapshotHook} 的既有契约。
     *
     * <p>刻意做成 setter 而非构造参数：装配层可整行删除而不影响其它构造路径
     * （P10「停用=删几行注册」）。
     */
    default void setAlertSink(SnapshotAlerts.Sink sink) {
        // 默认不产告警
    }

    /** 快照能力健康态。默认回答「不可用」，与 {@link #noop()} 语义一致。 */
    default SnapshotHealth health() {
        return SnapshotHealth.disabled("快照能力未启用（--no-snapshot 或无 git）");
    }
}
