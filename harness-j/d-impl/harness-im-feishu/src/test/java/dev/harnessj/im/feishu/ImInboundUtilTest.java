package dev.harnessj.im.feishu;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 入站文本清洗测试（A：语音/图片占位不得进 prompt）。
 *
 * <p>起因是实测事故：一条语音的 content 是 {@code <audio key="file_v3_…" duration="1s"/>}，
 * 它非空 → 绕过宿主原有的"空文本"分支 → 整串 XML 被当指令发给模型，白烧一轮，
 * 还把会话标题污染成了 {@code <audio key='file_v3_0018}。
 *
 * <p>比"漏拦"更危险的是<b>误伤</b>：本工程的日常用法是往机器人贴代码与 XML 片段，
 * 无条件剥标签等于静默篡改用户输入。所以"不该剥的必须原样保留"这几条断言
 * 比"该拦的拦住了"更重要。
 */
class ImInboundUtilTest {

    // ---------- 该拦的 ----------

    /** 真实语音消息（取自线上会话 fs-bb45435b827e 的第一条入站）。 */
    @Test
    void pureVoiceIsNotTreatedAsPrompt() {
        String raw = "<audio key=\"file_v3_0018g_cea56fad-e6d4-42e2-aba6-dd98dd814bdg\" duration=\"1s\"/>";
        assertTrue(ImInboundUtil.placeholderOnly(raw), "纯语音应判为无实质内容");
        assertEquals("", ImInboundUtil.placeholderOnly(raw) ? "" : ImInboundUtil.stripResourceTags(raw),
                "宿主拿到的文本必须为空，才会走「看不懂这条消息」分支");
    }

    @Test
    void imageAndFilePlaceholdersRecognized() {
        assertTrue(ImInboundUtil.placeholderOnly("<img key=\"img_v2_00abc\"/>"));
        assertTrue(ImInboundUtil.placeholderOnly("<media key=\"b6e1\" duration=\"12s\"/>"));
        assertTrue(ImInboundUtil.placeholderOnly("<file key=\"file_v3_x\" file_name=\"a.pdf\"/>"));
        assertTrue(ImInboundUtil.placeholderOnly("<video key=\"v1\"/>"));
        // 大小写与自闭合写法都认（飞书两种都发过）
        assertTrue(ImInboundUtil.placeholderOnly("<AUDIO key=\"x\" >"));
    }

    /** 多条资源拼在一起（连发图片）也应视为纯资源。 */
    @Test
    void multipleResourcesStillPlaceholder() {
        assertTrue(ImInboundUtil.placeholderOnly("<img key=\"a\"/><img key=\"b\"/>"));
    }

    // ---------- 不该误伤的 ----------

    /** 用户贴图同时写了话：必须保留文字、照常执行。 */
    @Test
    void mixedTextKeepsHumanWords() {
        String raw = "<img key=\"img_v2_00abc\"/> 这张图里的报错是什么原因";
        assertFalse(ImInboundUtil.placeholderOnly(raw), "带文字就不算纯资源");
        String stripped = ImInboundUtil.stripResourceTags(raw);
        assertTrue(stripped.contains("这张图里的报错是什么原因"));
        assertFalse(stripped.contains("img_v2_00abc"), "标签应被剥掉，别把 key 塞进 prompt");
    }

    /**
     * 最关键的一条：粘贴的 XML / 泛型 / 代码不能被当成飞书资源标签。
     * 误伤的表现是"我发的内容模型看到的少了一截"，比误触发更难被发现。
     */
    @Test
    void pastedXmlAndCodeUntouched() {
        String xml = "<dependency><groupId>dev.harnessj</groupId><artifactId>harness-im</artifactId></dependency>";
        assertFalse(ImInboundUtil.placeholderOnly(xml), "粘贴的 XML 不是资源占位");
        assertEquals(xml, ImInboundUtil.stripResourceTags(xml), "XML 必须一字不改");

        // 泛型与比较运算符连写，形似标签
        String java = "List<Map<String,Object>> m = new LinkedHashMap<>(); if (a<img && b>file) {}";
        assertFalse(ImInboundUtil.placeholderOnly(java));
        assertEquals(java, ImInboundUtil.stripResourceTags(java));

        // HTML 里的 <img src> 也是用户内容（本仓库有 harness-h5 前端，常贴这类片段）
        String html = "<img src=\"logo.png\" alt=\"logo\">";
        assertFalse(ImInboundUtil.placeholderOnly(html));
        assertEquals(html, ImInboundUtil.stripResourceTags(html));
    }

    /** 标签必须成对尖括号：孤立的 "<audio" 之类不应触发。 */
    @Test
    void unclosedAngleBracketNotMatched() {
        String prose = "这个 <audio 标签是飞书占位，帮我看看";
        assertFalse(ImInboundUtil.placeholderOnly(prose));
        assertTrue(ImInboundUtil.stripResourceTags(prose).contains("帮我看看"));
    }

    /** 只有标点残留时仍算纯资源（发图配一个句号，没有可执行的指令）。 */
    @Test
    void punctuationLeftoverStillPlaceholder() {
        assertTrue(ImInboundUtil.placeholderOnly("<img key=\"a\"/>。"));
        assertTrue(ImInboundUtil.placeholderOnly("<img key=\"a\"/> ？！"));
        // 但一个字的实义内容就该放行
        assertFalse(ImInboundUtil.placeholderOnly("<img key=\"a\"/>看"));
    }

    // ---------- 顺带覆盖既有 @ 清理 ----------

    @Test
    void mentionAndZeroWidthStripped() {
        assertEquals("看一下", ImInboundUtil.stripMentions("@_user_1 看一下").trim());
        // 零宽字符会让 "/history" 判不出斜杠指令（表现为被当普通文本发给模型）
        String withZeroWidth = "​/history";
        assertTrue(ImInboundUtil.stripMentions(withZeroWidth).startsWith("/"));
        assertEquals("", ImInboundUtil.stripMentions("@_user_1 @_all"));
        assertEquals("", ImInboundUtil.stripMentions(null));
    }

    @Test
    void shortIdSafe() {
        assertEquals("-", ImInboundUtil.shortId(null));
        assertEquals("abc", ImInboundUtil.shortId("abc"));
        String longId = ImInboundUtil.shortId("ou_15e374f620c2dffabd06e23d255d0482");
        assertTrue(longId.length() <= 12, "长 id 必须缩写，否则日志刷屏: " + longId);
        assertTrue(longId.contains("…"));
    }
}
