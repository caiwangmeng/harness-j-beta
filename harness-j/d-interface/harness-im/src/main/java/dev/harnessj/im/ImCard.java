package dev.harnessj.im;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 通道中立的交互卡片描述（渲染在 harness-cli 侧完成，实现层只负责翻成各家卡片 JSON）。
 *
 * <p>为什么不直接把飞书卡片 JSON 造在宿主里：那样宿主就写死了飞书形状，第二个通道（钉钉/Slack）
 * 进来时又得复制一份渲染逻辑——本工程已多次因「两份实现漂移」返工（{@code Main.doRevert} 就是为此合并的）。
 *
 * <p>用 sealed interface 表达块类型，实现层 switch 穷尽即可，新增块类型会编译期提醒所有通道跟上。
 */
public record ImCard(String title, String template, List<Block> blocks, List<Button> buttons, String footer) {

    /** template 取飞书语义：蓝=信息、橙=等待人工、绿=成功、红=失败/拒绝。实现层自行映射配色。 */
    public static final String T_INFO = "blue";
    public static final String T_WARN = "orange";
    public static final String T_OK = "green";
    public static final String T_DANGER = "red";

    public sealed interface Block permits Text, KeyValue, Divider, Code {
    }

    /** markdown 文本块（实现层按各家 markdown 子集转义）。 */
    public record Text(String markdown) implements Block {
    }

    public record KeyValue(String key, String value) implements Block {
    }

    public record Divider() implements Block {
    }

    /** 命令/diff 原文块：实现层应渲染成等宽、可横向滚动的样式。 */
    public record Code(String content) implements Block {
    }

    /**
     * 交互按钮。
     *
     * @param text  按钮文案
     * @param style primary | danger | default
     * @param value 回调载荷（宿主塞进 {@code action} 字段，点回来时原样交给 {@code ImHost.onCardAction}）
     */
    public record Button(String text, String style, Map<String, String> value) {
    }

    public static Builder of(String title) {
        return new Builder().title(title);
    }

    public static Builder of() {
        return new Builder();
    }

    /** 可变构造器：卡片是一次性产物，不做线程安全设计。 */
    public static final class Builder {
        private String title = "";
        private String template = T_INFO;
        private final List<Block> blocks = new ArrayList<>();
        private final List<Button> buttons = new ArrayList<>();
        private String footer = "";

        public Builder title(String t) {
            this.title = t == null ? "" : t;
            return this;
        }

        public Builder template(String t) {
            this.template = t == null ? T_INFO : t;
            return this;
        }

        public Builder text(String md) {
            if (md != null && !md.isBlank()) blocks.add(new Text(md));
            return this;
        }

        public Builder kv(String k, Object v) {
            blocks.add(new KeyValue(k, v == null ? "-" : String.valueOf(v)));
            return this;
        }

        public Builder div() {
            blocks.add(new Divider());
            return this;
        }

        public Builder code(String s) {
            if (s != null && !s.isBlank()) blocks.add(new Code(s));
            return this;
        }

        public Builder button(String text, String action, String... kv) {
            Map<String, String> v = new LinkedHashMap<>();
            v.put("action", action);
            for (int i = 0; i + 1 < kv.length; i += 2) v.put(kv[i], kv[i + 1]);
            buttons.add(new Button(text, styleOf(action), Map.copyOf(v)));
            return this;
        }

        public Builder footer(String f) {
            this.footer = f == null ? "" : f;
            return this;
        }

        /** 动作名决定配色：reject/stop 红，approve 绿，其余蓝。 */
        private static String styleOf(String action) {
            String a = action == null ? "" : action;
            if (a.startsWith("reject") || a.startsWith("stop") || a.startsWith("delete")) return "danger";
            if (a.startsWith("approve") || a.startsWith("answer") || a.startsWith("run")) return "primary";
            return "default";
        }

        public ImCard build() {
            return new ImCard(title, template, List.copyOf(blocks), List.copyOf(buttons), footer);
        }
    }

    public boolean hasButtons() {
        return !buttons.isEmpty();
    }

    /** 纯文本形态（通道不支持卡片、或卡片发送失败时降级用）。 */
    public String asText() {
        StringBuilder sb = new StringBuilder();
        if (title != null && !title.isBlank()) sb.append("**").append(title).append("**\n");
        for (Block b : blocks) {
            if (b instanceof Text t) sb.append(t.markdown()).append('\n');
            else if (b instanceof KeyValue kv) sb.append(kv.key()).append(": ").append(kv.value()).append('\n');
            else if (b instanceof Divider) sb.append("───\n");
            else if (b instanceof Code c) sb.append("```\n").append(c.content()).append("\n```\n");
        }
        if (footer != null && !footer.isBlank()) sb.append('\n').append(footer);
        return sb.toString();
    }
}
