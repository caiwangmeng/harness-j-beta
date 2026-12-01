package dev.harnessj.tool;

import java.util.List;
import java.util.Map;

/**
 * 工具执行结果。isError=true 时不崩溃引擎，作为 Observation 回传模型自纠错。[JC F-05]
 */
public record ToolOutput(String title, String output, Map<String, Object> metadata,
                         List<Attachment> attachments, boolean isError) {

    public static ToolOutput ok(String output) {
        return new ToolOutput("", output, Map.of(), List.of(), false);
    }

    public static ToolOutput ok(String title, String output) {
        return new ToolOutput(title, output, Map.of(), List.of(), false);
    }

    public static ToolOutput error(String output) {
        return new ToolOutput("", output, Map.of(), List.of(), true);
    }

    public ToolOutput withMeta(String k, Object v) {
        var m = new java.util.HashMap<>(metadata);
        m.put(k, v);
        return new ToolOutput(title, output, m, attachments, isError);
    }

    public record Attachment(String mime, String dataUrl) {
    }
}
