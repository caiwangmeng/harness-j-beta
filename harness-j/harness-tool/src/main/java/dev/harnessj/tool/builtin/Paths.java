package dev.harnessj.tool.builtin;

import java.nio.file.Path;

/**
 * 路径解析：相对 workDir 拼接 + normalize。[JC F-06]
 */
final class Paths {

    private Paths() {
    }

    static Path resolveIn(Path workDir, String raw) {
        if (raw == null || raw.isBlank()) return null;
        Path p = Path.of(raw);
        if (!p.isAbsolute()) p = workDir.resolve(raw);
        return p.normalize();
    }
}
