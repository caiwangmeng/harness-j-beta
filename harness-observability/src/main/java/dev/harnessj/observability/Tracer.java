package dev.harnessj.observability;

import dev.harnessj.ctx.Span;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Span 树 → JSON 导出 `.harness/traces/trace_*.json`。[JC F-20]
 */
public final class Tracer {

    private Tracer() {
    }

    public static Path export(Span root, Path dataDir, String sessionId) throws IOException {
        Path dir = dataDir.resolve("traces");
        Files.createDirectories(dir);
        Path file = dir.resolve("trace_" + sessionId + "_" + System.currentTimeMillis() + ".json");
        Files.writeString(file, toJson(root), StandardCharsets.UTF_8);
        return file;
    }

    public static String toJson(Span s) {
        StringBuilder sb = new StringBuilder();
        write(s, sb);
        return sb.toString();
    }

    private static void write(Span s, StringBuilder sb) {
        sb.append("{\"name\":\"").append(esc(s.name())).append("\"")
                .append(",\"duration_ms\":").append(s.durationMillis());
        if (!s.attributes().isEmpty()) {
            sb.append(",\"attributes\":{");
            boolean first = true;
            for (var e : s.attributes().entrySet()) {
                if (!first) sb.append(',');
                first = false;
                sb.append('"').append(esc(e.getKey())).append("\":\"").append(esc(String.valueOf(e.getValue()))).append('"');
            }
            sb.append('}');
        }
        if (!s.children().isEmpty()) {
            sb.append(",\"children\":[");
            for (int i = 0; i < s.children().size(); i++) {
                if (i > 0) sb.append(',');
                write(s.children().get(i), sb);
            }
            sb.append(']');
        }
        sb.append('}');
    }

    private static String esc(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "");
    }
}
