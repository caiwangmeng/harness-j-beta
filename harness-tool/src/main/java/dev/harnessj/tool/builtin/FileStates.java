package dev.harnessj.tool.builtin;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 文件状态跟踪：记录"上次 read 时"的内容哈希，供 edit 做 CAS 防陈旧写。[OC file-mutation.ts:144][详细设计 §5.2]
 * 进程级单例即可（引擎无状态、单 workDir 主流程）。
 */
public final class FileStates {

    private static final ConcurrentHashMap<String, String> READ_HASH = new ConcurrentHashMap<>();

    private FileStates() {
    }

    private static String hash(String content) {
        return Integer.toHexString(content.hashCode()) + ":" + content.length();
    }

    public static void recordRead(Path p, String content) {
        READ_HASH.put(p.toAbsolutePath().toString(), hash(content));
    }

    public static boolean wasRead(Path p) {
        return READ_HASH.containsKey(p.toAbsolutePath().toString());
    }

    public static boolean unchangedSinceRead(Path p, String currentDiskContent) {
        String prev = READ_HASH.get(p.toAbsolutePath().toString());
        return prev != null && prev.equals(hash(currentDiskContent));
    }

    public static void markChanged(Path p, String newContent) {
        READ_HASH.put(p.toAbsolutePath().toString(), hash(newContent));
    }

    public static String readUtf8(Path p) {
        try {
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }
}
