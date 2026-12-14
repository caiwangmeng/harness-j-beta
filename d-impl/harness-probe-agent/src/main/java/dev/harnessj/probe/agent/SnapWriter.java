package dev.harnessj.probe.agent;

import dev.harnessj.probe.ProbeDefaults;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;

/**
 * 体征快照落盘（{@code probe.json}）。
 *
 * <p>为什么写文件而不是开诊断端口（方案 A）：本机只有 2 核、48080 已经占着，且探针的价值在
 * 「进程没了还得能看到它最后是什么样」——文件天然满足，端口进程一死就没了，还多一个能被打的开环面。
 * 代价是读到的是上一拍（≤ interval 秒）的数，{@code observedAt} 字段把这件事写明，不装成实时。
 *
 * <p>手写 JSON（不引 jackson）：agent jar 要能在核心 fat jar 之外独立运行，且这里只序列化
 * {@code Number}/{@code Boolean}/{@code String} 三种值，20 行比一个依赖划算。
 *
 * <p>写法照 {@code WriteTool}：临时文件 + {@code ATOMIC_MOVE}，读侧永远只会看到完整文件。
 */
final class SnapWriter {

    private SnapWriter() {
    }

    static void write(ProbeConfig cfg, Map<String, Object> data) {
        Path target = cfg.dir().resolve(ProbeDefaults.SNAPSHOT_FILE);
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        StringBuilder sb = new StringBuilder(1024);
        sb.append('{');
        boolean first = true;
        for (Map.Entry<String, Object> e : data.entrySet()) {
            if (e.getValue() == null) continue;
            if (!first) sb.append(',');
            first = false;
            str(sb, e.getKey()).append(':');
            val(sb, e.getValue());
        }
        sb.append('}').append(System.lineSeparator());
        try {
            Files.createDirectories(cfg.dir());
            Files.writeString(tmp, sb, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException notAtomic) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Throwable io) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignore) {
                // 连临时文件都删不掉：磁盘已经出问题了，探针闭嘴（主流程不该被观测拖住）
            }
        }
    }

    private static StringBuilder val(StringBuilder sb, Object v) {
        if (v instanceof Boolean || v instanceof Number) return sb.append(v);
        return str(sb, String.valueOf(v));
    }

    private static StringBuilder str(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.append('"');
    }
}
