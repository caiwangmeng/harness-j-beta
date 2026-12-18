package dev.harnessj.im.feishu;

import dev.harnessj.im.ImCard;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link ImCard} → 飞书 interactive 卡片的 JSON 结构。
 *
 * <p><b>刻意返回 Map 而不是 JSON 字符串</b>：SDK 的 {@code SendInput.card(Map)} /
 * {@code LarkChannel.updateCard(String, Map)} 都收 Map 并由其内置 gson 序列化。自己拼 JSON 文本
 * 要么引 jackson（外挂包里凭空多一份 JSON 库，还有版本打架风险），要么手写转义（必然漏）。
 *
 * <p>卡片协议用 tag 体系（{@code div/lark_md/hr/note/action/button}），是飞书服务端校验的白名单
 * 字段；不认识的字段服务端会忽略而非报错，所以宁可少写也不要臆造。
 */
final class FeishuCards {

    private FeishuCards() {
    }

    /** 卡片体上限（飞书对单个卡片 JSON 有尺寸限制，超了直接发失败）。留足余量。 */
    private static final int MAX_TEXT_CHARS = 3500;

    static Map<String, Object> toCard(ImCard c) {
        Map<String, Object> card = new LinkedHashMap<>();

        Map<String, Object> config = new LinkedHashMap<>();
        config.put("wide_screen_mode", true);
        // update_multi=true：同一张卡片可被多次原地更新（审批按钮点完要刷成「已批准」）。
        config.put("update_multi", true);
        card.put("config", config);

        if (c.title() != null && !c.title().isBlank()) {
            Map<String, Object> header = new LinkedHashMap<>();
            header.put("template", safeTemplate(c.template()));
            header.put("title", plain(oneLine(c.title(), 120)));
            card.put("header", header);
        }

        List<Object> elements = new ArrayList<>();
        for (ImCard.Block b : c.blocks()) {
            Map<String, Object> el = block(b);
            if (el != null) elements.add(el);
        }
        if (c.footer() != null && !c.footer().isBlank()) {
            Map<String, Object> note = new LinkedHashMap<>();
            note.put("tag", "note");
            note.put("elements", List.of(plain(truncate(c.footer(), 400))));
            elements.add(note);
        }
        if (!c.buttons().isEmpty()) {
            List<Object> actions = new ArrayList<>();
            for (ImCard.Button btn : c.buttons()) actions.add(button(btn));
            Map<String, Object> act = new LinkedHashMap<>();
            act.put("tag", "action");
            act.put("actions", actions);
            elements.add(act);
        }
        if (elements.isEmpty()) elements.add(md(" "));
        card.put("elements", elements);
        return card;
    }

    private static Map<String, Object> block(ImCard.Block b) {
        Map<String, Object> div = new LinkedHashMap<>();
        if (b instanceof ImCard.Text t) {
            div.put("tag", "div");
            div.put("text", larkMd(truncate(t.markdown(), MAX_TEXT_CHARS)));
            return div;
        }
        if (b instanceof ImCard.KeyValue kv) {
            div.put("tag", "div");
            // fields 两列布局：键左值右，命令与路径这类短字段比塞进一行更易读。
            div.put("fields", List.of(field(plain(kv.key()), false), field(larkMd(inline(kv.value())), true)));
            return div;
        }
        if (b instanceof ImCard.Divider) {
            Map<String, Object> hr = new LinkedHashMap<>();
            hr.put("tag", "hr");
            return hr;
        }
        if (b instanceof ImCard.Code code) {
            // 卡片没有原生代码块，用 lark_md 的三反引号；换行必须保留，故不折行。
            div.put("tag", "div");
            div.put("text", larkMd("```\n" + truncate(code.content(), MAX_TEXT_CHARS) + "\n```"));
            return div;
        }
        return null;
    }

    private static Map<String, Object> button(ImCard.Button btn) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("tag", "button");
        b.put("text", plain(btn.text()));
        b.put("type", safeStyle(btn.style()));
        // value 原样回传：宿主在 ImCard.Button 里放 action/id 等路由字段。
        b.put("value", new LinkedHashMap<String, Object>(btn.value()));
        return b;
    }

    /** is_short=true 让该列只占半宽（键列长、值列短时的两列布局）。 */
    private static Map<String, Object> field(Map<String, Object> text, boolean isShort) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("tag", "div");
        f.put("text", text);
        f.put("is_short", isShort);
        return f;
    }

    private static Map<String, Object> plain(String s) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("tag", "plain_text");
        t.put("content", s == null ? "" : s);
        return t;
    }

    private static Map<String, Object> larkMd(String s) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("tag", "lark_md");
        t.put("content", s == null ? "" : s);
        return t;
    }

    private static Map<String, Object> md(String s) {
        Map<String, Object> div = new LinkedHashMap<>();
        div.put("tag", "div");
        div.put("text", larkMd(s));
        return div;
    }

    /** 配色只接受飞书认识的模板名，未知一律退回 blue（写错会让整张卡片发送失败）。 */
    private static String safeTemplate(String t) {
        if (t == null) return ImCard.T_INFO;
        return switch (t) {
            case ImCard.T_OK, ImCard.T_DANGER, ImCard.T_WARN, ImCard.T_INFO -> t;
            default -> ImCard.T_INFO;
        };
    }

    private static String safeStyle(String s) {
        if ("danger".equals(s) || "primary".equals(s)) return s;
        return "default";
    }

    /** KeyValue 的值可能是整条命令：折成单行并压掉反引号，避免破坏 lark_md 结构。 */
    private static String inline(String s) {
        if (s == null) return "";
        return s.replace('\n', ' ').replace('\r', ' ').trim();
    }

    private static String oneLine(String s, int max) {
        String t = inline(s);
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "\n…（已截断）";
    }
}
