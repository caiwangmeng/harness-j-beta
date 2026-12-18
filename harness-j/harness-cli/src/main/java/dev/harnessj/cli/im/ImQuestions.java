package dev.harnessj.cli.im;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;

/**
 * question 工具的 questionsJson → 可读结构。
 *
 * <p><b>两种形状都要吃</b>：{@code QuestionTool} 传的是 {@code args.get("questions")} 的数组原文，
 * 但 {@code QuestionManager.count} 同时容忍 {@code {questions:[...]}} 的对象包法。
 * 本类与它保持同一判据——否则会出现"引擎算 1 题、卡片列 3 题"这种对不上的进度。
 *
 * <p>解析失败不抛：返回单题（把原文当题干）。IM 推送失败可以补，把 serve 的审批链卡死不行。
 */
final class ImQuestions {

    private static final ObjectMapper M = new ObjectMapper();

    record Q(String question, String header, List<String> options, boolean multiple) {
    }

    private ImQuestions() {
    }

    static List<Q> parse(String json) {
        if (json == null || json.isBlank()) return List.of(new Q("（模型未给出题目内容）", "", List.of(), false));
        JsonNode arr;
        try {
            JsonNode n = M.readTree(json);
            arr = n.isArray() ? n : (n.isObject() && n.path("questions").isArray() ? n.get("questions") : null);
        } catch (Exception bad) {
            // 非法 JSON：退化成单题自由作答，与 QuestionManager.count 的"退化成 1 题"同口径。
            return List.of(new Q(ImView.cut(json, 600), "", List.of(), false));
        }
        if (arr == null || arr.isEmpty()) return List.of(new Q("（模型未给出题目内容）", "", List.of(), false));
        List<Q> out = new ArrayList<>();
        for (JsonNode q : arr) {
            String text = q.path("question").asText("");
            if (text.isBlank()) text = q.path("content").asText("");
            if (text.isBlank()) text = "(未命名问题)";
            List<String> opts = new ArrayList<>();
            JsonNode os = q.path("options");
            if (os.isArray()) {
                for (JsonNode o : os) {
                    // options 既可能是对象 {label,description}，也可能被模型写成裸字符串数组
                    String label = o.isObject() ? o.path("label").asText("") : o.asText("");
                    if (!label.isBlank()) opts.add(ImView.oneLine(label, 40));
                }
            }
            out.add(new Q(ImView.cut(text, 500), q.path("header").asText(""), List.copyOf(opts),
                    q.path("multiple").asBoolean(false)));
        }
        return List.copyOf(out);
    }
}
