package dev.harnessj.schema;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

/**
 * Message/Part 的 JSON 编解码（store 落库与 provider 线格式共用）。schema 层唯一带 IO 逻辑的类。
 */
public final class MessageJson {

    private static final ObjectMapper M = new ObjectMapper();

    private MessageJson() {
    }

    public static String toJson(Message msg) {
        ObjectNode n = M.createObjectNode();
        n.put("id", msg.id());
        n.put("role", msg.role().name());
        if (msg.toolCallId() != null) n.put("toolCallId", msg.toolCallId());
        if (msg.finishReason() != null) n.put("finishReason", msg.finishReason());
        n.put("summary", msg.summary());
        n.put("createdAt", msg.createdAt());
        if (msg.usage() != null) {
            ObjectNode u = n.putObject("usage");
            u.put("input", msg.usage().input());
            u.put("output", msg.usage().output());
            u.put("reasoning", msg.usage().reasoning());
            u.put("cacheRead", msg.usage().cacheRead());
            u.put("cacheWrite", msg.usage().cacheWrite());
        }
        ArrayNode ps = n.putArray("parts");
        for (Part p : msg.parts()) ps.add(partNode(p));
        return n.toString();
    }

    public static Message fromJson(String json) {
        try {
            JsonNode n = M.readTree(json);
            Message.Role role = Message.Role.valueOf(n.path("role").asText());
            List<Part> parts = new ArrayList<>();
            for (JsonNode p : n.path("parts")) parts.add(toPart(p));
            JsonNode u = n.path("usage");
            Message.Usage usage = u.isObject()
                    ? new Message.Usage(u.path("input").asInt(), u.path("output").asInt(), u.path("reasoning").asInt(),
                    u.path("cacheRead").asInt(), u.path("cacheWrite").asInt())
                    : null;
            return new Message(n.path("id").asText(), role,
                    n.hasNonNull("toolCallId") ? n.get("toolCallId").asText() : null,
                    parts, usage,
                    n.hasNonNull("finishReason") ? n.get("finishReason").asText() : null,
                    n.path("summary").asBoolean(false),
                    n.path("createdAt").asLong(System.currentTimeMillis()));
        } catch (Exception e) {
            throw new IllegalArgumentException("bad message json: " + e.getMessage(), e);
        }
    }

    private static ObjectNode partNode(Part p) {
        ObjectNode n = M.createObjectNode();
        if (p instanceof Part.Text t) {
            n.put("k", "text").put("text", t.text()).put("synthetic", t.synthetic());
        } else if (p instanceof Part.Reasoning r) {
            n.put("k", "reasoning").put("text", r.text()).put("startMs", r.startMs()).put("endMs", r.endMs());
        } else if (p instanceof Part.ToolCallPart tc) {
            n.put("k", "tool").put("callId", tc.callId()).put("name", tc.name());
            if (tc.arguments() != null) n.put("arguments", tc.arguments());
            n.set("state", stateNode(tc.state()));
        } else if (p instanceof Part.CompactionTask c) {
            n.put("k", "compaction").put("auto", c.auto()).put("overflow", c.overflow())
                    .put("completed", c.completed());
            if (c.tailStartId() != null) n.put("tailStartId", c.tailStartId());
        } else if (p instanceof Part.StepFinish sf) {
            n.put("k", "stepfinish");
            if (sf.snapshotHash() != null) n.put("snapshotHash", sf.snapshotHash());
            if (sf.usage() != null) {
                ObjectNode u = n.putObject("usage");
                u.put("input", sf.usage().input());
                u.put("output", sf.usage().output());
                u.put("reasoning", sf.usage().reasoning());
                u.put("cacheRead", sf.usage().cacheRead());
                u.put("cacheWrite", sf.usage().cacheWrite());
            }
        }
        return n;
    }

    private static ObjectNode stateNode(Part.ToolState st) {
        ObjectNode n = M.createObjectNode();
        if (st instanceof Part.ToolState.Pending) n.put("s", "pending");
        else if (st instanceof Part.ToolState.Running r) n.put("s", "running").put("at", r.startedAt());
        else if (st instanceof Part.ToolState.Completed c) {
            n.put("s", "completed").put("at", c.completedAt());
            if (c.compactedAt() != null) n.put("compactedAt", c.compactedAt());
            n.put("output", c.output() == null ? "" : c.output());
        } else if (st instanceof Part.ToolState.Failed f) {
            n.put("s", "failed").put("at", f.at()).put("error", f.error()).put("interrupted", f.interrupted());
            if (f.compactedAt() != null) n.put("compactedAt", f.compactedAt());
        }
        return n;
    }

    private static Part toPart(JsonNode n) {
        return switch (n.path("k").asText()) {
            case "text" -> new Part.Text(n.path("text").asText(), n.path("synthetic").asBoolean(false));
            case "reasoning" ->
                    new Part.Reasoning(n.path("text").asText(), n.path("startMs").asLong(), n.path("endMs").asLong());
            case "tool" -> new Part.ToolCallPart(n.path("callId").asText(), n.path("name").asText(),
                    n.hasNonNull("arguments") ? n.get("arguments").asText() : null, toState(n.path("state")));
            case "compaction" -> new Part.CompactionTask(n.path("auto").asBoolean(), n.path("overflow").asBoolean(),
                    n.path("completed").asBoolean(), n.hasNonNull("tailStartId") ? n.get("tailStartId").asText() : null);
            case "stepfinish" -> new Part.StepFinish(n.has("usage") ? new Message.Usage(
                    n.path("usage").path("input").asInt(), n.path("usage").path("output").asInt(),
                    n.path("usage").path("reasoning").asInt(), n.path("usage").path("cacheRead").asInt(),
                    n.path("usage").path("cacheWrite").asInt()) : null,
                    n.hasNonNull("snapshotHash") ? n.get("snapshotHash").asText() : null);
            default -> new Part.Text("", true);
        };
    }

    private static Part.ToolState toState(JsonNode n) {
        return switch (n.path("s").asText()) {
            case "running" -> new Part.ToolState.Running(n.path("at").asLong());
            case "completed" -> new Part.ToolState.Completed(n.path("at").asLong(),
                    n.hasNonNull("compactedAt") ? n.get("compactedAt").asLong() : null, n.path("output").asText(""));
            case "failed" -> new Part.ToolState.Failed(n.path("at").asLong(), n.path("error").asText(""),
                    n.path("interrupted").asBoolean(false),
                    n.hasNonNull("compactedAt") ? n.get("compactedAt").asLong() : null);
            default -> new Part.ToolState.Pending();
        };
    }
}
