package dev.harnessj.schema;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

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

    /**
     * 历史回放专用序列化：输出该消息 JSON 并补 {@code "seq"} 字段，且对可能超长的字段按
     * {@code maxChars} 截断，被截断的对象补 {@code "cut":true} 与 {@code "rawLen":<原字符数>}，
     * 供前端渲染"展开全文/完整 diff"并按 {@code /api/raw} 回源。[历史分页方案 §3.3]
     *
     * <p>与 {@link #toJson(Message)} 的区别：后者是<b>落库真源，必须无损</b>；本方法只是给浏览器
     * 看的视图，允许有损截断。截断只按字符数切，不做行对齐、不吞换行语义（前端自己按行摘要）。
     *
     * <p>{@code maxChars <= 0} 视为「不截断」——{@code /api/history?all=1} 的排障回退就靠这个
     * 口径拿到与旧接口等价的完整视图，不必再写第二套序列化。
     *
     * @param seq 该消息在会话内的游标（store 的 message.seq 列）。{@code <= 0} 表示未知，不写字段。
     */
    public static String toHistoryJson(Message msg, long seq, int maxChars) {
        return toHistoryJson(msg, seq, maxChars, null);
    }

    /**
     * 同上，并把本次实际截断了几处、最大原始长度回填进 {@code out}
     * （{@code out[0]=截断字段数, out[1]=最大 rawLen}），供调用方按页汇总打一条日志——
     * 逐字段刷屏是排查卡顿的敌人，而"到底切了多少"又是判断视图是否失真唯一的现场。传 null 即不统计。
     */
    public static String toHistoryJson(Message msg, long seq, int maxChars, long[] out) {
        ObjectNode n;
        try {
            n = (ObjectNode) M.readTree(toJson(msg));
        } catch (Exception impossible) {
            // toJson 自己产出的串必然合法；真读不回来就是上面代码写错了，直接暴露别静默降级。
            throw new IllegalStateException("history view broken for " + msg.id(), impossible);
        }
        if (seq > 0) n.put("seq", seq);
        if (maxChars <= 0) return n.toString();
        for (JsonNode p : n.path("parts")) {
            if (!(p instanceof ObjectNode part)) continue;
            String k = part.path("k").asText();
            if ("text".equals(k) || "reasoning".equals(k)) {
                cutField(part, "text", maxChars, out);
            } else if ("tool".equals(k)) {
                // arguments 也长（edit_file 的 old_text/new_text 全在里面，是 diff 的原料）。
                // 但**不能整串 substring**：那会把 JSON 切成半截，前端 parseArgs 直接失败 →
                // 工具标题退化成乱码串、diff 算不出来、连「展开完整 diff」的入口都拿不到
                // （入口挂在"有 diff 被折叠"上）。所以切内部字符串值、保持外层结构合法。
                cutArguments(part, maxChars, out);
                if (part.get("state") instanceof ObjectNode st) {
                    cutField(st, "output", maxChars, out);   // Completed
                    cutField(st, "error", maxChars, out);    // Failed
                }
            }
            // compaction / stepfinish 是小对象（无长文本字段），刻意不动
        }
        return n.toString();
    }

    /**
     * {@code arguments} 本身是<b>一段 JSON 文本</b>（工具原始入参）。整串 substring 会把它切成
     * 非法 JSON —— 前端 {@code parseArgs} 返回 {@code {}}，于是工具标题退化成半截乱码串、
     * edit_file 的 diff 根本算不出来、连「展开完整 diff」的入口都挂不上（实测 seq=5999 的
     * 129828 字符入参切到 4000 后就是这种状态）。
     *
     * <p>所以改成"保持外层结构合法的字段级截断"：把每个字符串叶子按平摊预算切短，
     * 键名与 JSON 骨架原样保留。总长必然 {@code <= maxChars + 骨架开销}，且前端仍能
     * 解析出入参、算出前缀 diff 预览、并拿到 cut/rawLen 去挂展开入口。
     */
    private static void cutArguments(ObjectNode part, int maxChars, long[] out) {
        if (!part.hasNonNull("arguments")) return;
        String v = part.get("arguments").asText();
        if (v.length() <= maxChars) return;
        JsonNode args;
        try {
            args = M.readTree(v);
        } catch (Exception notJson) {
            cutField(part, "arguments", maxChars, out);   // 本来就不是 JSON：只能整串切，无结构可保
            return;
        }
        int[] touched = new int[1];
        cutLeaves(args, budget(args, maxChars), touched);
        // 切完叶子仍然超预算，说明"装不下的不是值而是结构本身"（键名极多的入参，实测 401 键
        // 的骨架单独就有 27KB）。此时唯一还能压体积且不破坏 JSON 的办法是整键丢弃——
        // 宁可少给几个字段，也要同时保住"能 JSON.parse"和"页体积有界"两条。
        int dropped = dropToFit(args, maxChars);
        if (touched[0] == 0 && dropped == 0) return;   // 什么都没动就别打 cut 标记
        part.put("arguments", args.toString());
        part.put("cut", true);
        part.put("rawLen", v.length());
        if (out != null) {
            out[0]++;
            if (v.length() > out[1]) out[1] = v.length();
        }
    }

    /**
     * 每个"要切的字符串"能分到多少字符。
     *
     * <p>不能简单 {@code maxChars / 字符串叶子数}：短字符串根本不会被切，把它们算进分母会
     * 稀释预算，把该切的字段切得过短（实测 5 个字段的入参里，1333 会掉到 1000，白白丢三成内容）。
     * 做法是灌水式（water-filling）：叶子按长度升序，先假设全部均分；"本来就短于份额、切不动"
     * 的叶子按原长保留并退出分母，余量继续在剩下的长叶之间均分，取第一个自洽的份额。
     * 最后扣掉 JSON 骨架开销（键名、引号、括号、转义），保证整体仍受 maxChars 约束。
     */
    private static int budget(JsonNode args, int maxChars) {
        List<Integer> lens = new ArrayList<>();
        collectLens(args, lens);
        int n = lens.size();
        if (n == 0) return maxChars;
        Collections.sort(lens);
        // 骨架开销 = 序列化总长 - 所有字符串值内容之和
        int sum = 0;
        for (int v : lens) sum += v;
        int skeleton = Math.max(0, args.toString().length() - sum);
        int room = Math.max(64, maxChars - skeleton);
        int used = 0;
        for (int k = 0; k < n; k++) {
            int share = (room - used) / (n - k);
            if (share < 64) return 64;                 // 长叶太多，预算已尽：给到下限，宁可整体略短
            if (lens.get(k) > share) return Math.max(64, share);   // k..n-1 都要切，份额自洽
            used += lens.get(k);                        // 第 k 个切不动，按原长保留并退出分母
        }
        return Math.max(64, room / n);                  // 全都短于均分：等于没得切
    }

    /**
     * 结构本身超预算时整成员丢弃，直到序列化长度回到 {@code maxChars} 附近。
     *
     * <p>一次遍历收集所有可删成员（含其子树的估算占地），按体积降序删到"预计已够"为止 ——
     * 比"每轮重扫找最大"少一个数量级（后者对 401 键的极端入参是 O(轮数 × 全树)）。
     * 删的是最占地方的成员，所以 path/command 一类短而有用的键会先留下。
     *
     * <p>两处必须小心：
     * <ul>
     *   <li>删掉一个容器后，它内部成员登记过的条目就成了<strong>悬挂引用</strong>，
     *       再"删一次"等于白删（saved 虚高而体积没变）→ 用 removed 集合跳过；</li>
     *   <li>数组删除会让后续下标整体左移，按旧下标删会删错元素 → 一律按节点引用定位。</li>
     * </ul>
     *
     * @return 实际丢弃的成员数
     */
    private static int dropToFit(JsonNode n, int maxChars) {
        int total = n.toString().length();
        int over = total - maxChars;
        if (over <= 0) return 0;
        List<Object[]> cand = new ArrayList<>();   // [host, key|childNode, 估算占地]
        collectDropCandidates(n, cand);
        cand.sort((x, y) -> (Integer) y[2] - (Integer) x[2]);
        Set<JsonNode> removed = Collections.newSetFromMap(new IdentityHashMap<>());
        int dropped = 0, saved = 0;
        for (Object[] c : cand) {
            if (saved >= over) break;
            if (!dropOne(c, removed)) continue;
            saved += (Integer) c[2];
            dropped++;
        }
        // 精确收口：估算与真实序列化之间存在每成员 1~2 字符的误差，成员越多累积越大
        // （实测 401 键的入参按估算删够后仍超 614 字符）。从**最大**的残留成员补删，
        // 通常一两轮就回到阈值内——刻意不是从最小的删起：既少几轮，也保住小而有用的键。
        // 此时文档已缩到 ~maxChars 量级，逐次 toString 的代价可接受（不是主循环那种全量重扫）。
        for (int i = 0, guard = 0; i < cand.size() && guard < 64; i++) {
            if (n.toString().length() <= maxChars) break;
            if (dropOne(cand.get(i), removed)) {
                dropped++;
                guard++;
            }
        }
        return dropped;
    }

    /** 按登记信息删掉一个成员；宿主已被整体丢弃 / 键已不在 / 数组里找不到该引用时返回 false。 */
    private static boolean dropOne(Object[] c, Set<JsonNode> removed) {
        Object host = c[0];
        if (removed.contains((JsonNode) host)) return false;   // 宿主已被整体丢弃
        if (host instanceof ObjectNode o) {
            String k = (String) c[1];
            if (!o.has(k)) return false;
            removed.add(o.get(k));
            o.remove(k);
            return true;
        }
        if (host instanceof ArrayNode a) {
            JsonNode child = (JsonNode) c[1];
            for (int j = 0; j < a.size(); j++) {
                if (a.get(j) == child) {
                    removed.add(child);
                    a.remove(j);
                    return true;
                }
            }
            return false;
        }
        return false;
    }

    /** 候选项登记 host + 成员本身（数组按引用定位，不按会漂移的下标）。 */
    private static void collectDropCandidates(JsonNode n, List<Object[]> out) {
        if (n.isObject()) {
            Iterator<String> it = n.fieldNames();
            while (it.hasNext()) {
                String k = it.next();
                JsonNode c = n.get(k);
                out.add(new Object[]{n, k, k.length() + c.toString().length() + 6});
                collectDropCandidates(c, out);
            }
        } else if (n.isArray()) {
            for (int i = 0; i < n.size(); i++) {
                JsonNode c = n.get(i);
                out.add(new Object[]{n, c, c.toString().length() + 2});
                collectDropCandidates(c, out);
            }
        }
    }

    private static void collectLens(JsonNode n, List<Integer> out) {
        if (n == null) return;
        if (n.isTextual()) {
            out.add(n.asText().length());
            return;
        }
        if (n.isObject() || n.isArray()) for (JsonNode c : n) collectLens(c, out);
    }

    private static void cutLeaves(JsonNode n, int per, int[] touched) {
        if (n instanceof ObjectNode o) {
            for (Iterator<String> it = o.fieldNames(); it.hasNext(); ) {
                String f = it.next();
                JsonNode c = o.get(f);
                if (c.isTextual() && c.asText().length() > per) {
                    o.put(f, c.asText().substring(0, per));
                    touched[0]++;
                } else {
                    cutLeaves(c, per, touched);
                }
            }
        } else if (n instanceof ArrayNode a) {
            for (int i = 0; i < a.size(); i++) {
                JsonNode c = a.get(i);
                if (c.isTextual() && c.asText().length() > per) {
                    a.set(i, TextNode.valueOf(c.asText().substring(0, per)));
                    touched[0]++;
                } else {
                    cutLeaves(c, per, touched);
                }
            }
        }
    }

    /**
     * 命中阈值才改字段并补标记；未超限的字段一个多余键都不写（否则前端 {@code p.cut} 判断会失真，
     * 且每条消息白搭两个字段，页体积分级涨）。
     */
    private static void cutField(ObjectNode host, String field, int maxChars, long[] out) {
        if (!host.hasNonNull(field)) return;
        String v = host.get(field).asText();
        if (v.length() <= maxChars) return;
        host.put(field, v.substring(0, maxChars));
        host.put("cut", true);
        host.put("rawLen", v.length());
        if (out != null) {
            out[0]++;
            if (v.length() > out[1]) out[1] = v.length();
        }
    }

    private static ObjectNode partNode(Part p) {
        ObjectNode n = M.createObjectNode();
        if (p instanceof Part.Text t) {
            n.put("k", "text").put("text", t.text()).put("synthetic", t.synthetic());
            // origin 仅在有标注时写：旧库行/未标注路径不产生多余字段，也让前端能区分"没标"与"标了 HUMAN"
            if (t.origin() != null) n.put("origin", t.origin().name());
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

    /**
     * origin 读取：缺字段（旧库行）与<b>无法识别的取值</b>都回落 null（未标注），绝不抛。
     * 将来新增枚举值时，旧版本读新库仍可用——反序列化炸在存储层是不可接受的。
     */
    private static Part.Origin readOrigin(JsonNode n) {
        if (!n.hasNonNull("origin")) return null;
        try {
            return Part.Origin.valueOf(n.get("origin").asText());
        } catch (IllegalArgumentException ignore) {
            return null;
        }
    }

    private static Part toPart(JsonNode n) {
        return switch (n.path("k").asText()) {
            case "text" -> new Part.Text(n.path("text").asText(), n.path("synthetic").asBoolean(false),
                    readOrigin(n));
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
