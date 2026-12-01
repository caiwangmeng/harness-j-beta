package dev.harnessj.snapshot;

import java.nio.file.Path;
import java.util.List;

/**
 * 引擎的快照钩子：track 在每轮流开始前调用，返回 commit 记入 StepFinish part。
 */
public interface SnapshotHook {

    static SnapshotHook noop() {
        return new SnapshotHook() {
            public boolean available() {
                return false;
            }

            public String track() {
                return null;
            }

            public List<String[]> filesChanged(String a, String b) {
                return List.of();
            }

            public void revert(String to) {
            }

            public String contentAt(String c, Path f) {
                return null;
            }
        };
    }

    boolean available();

    String track();

    List<String[]> filesChanged(String fromCommit, String toCommit);

    void revert(String toCommit);

    String contentAt(String commit, Path file);
}
