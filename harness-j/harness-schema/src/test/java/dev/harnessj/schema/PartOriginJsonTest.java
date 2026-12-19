package dev.harnessj.schema;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * origin 的 JSON 往返 + <b>旧库兼容</b>。
 *
 * <p>兼容是这里唯一真正要命的点：{@code origin} 是后加字段，历史库里所有 text part 都没有它。
 * 读侧一旦抛异常（或默认成 HUMAN 把工具输出误标），整个会话历史就读不出来了——
 * 存储层炸在反序列化上，比注入不可辨识严重得多。
 */
class PartOriginJsonTest {

    @Test
    void roundTrip_preservesOrigin() {
        Message m = Message.observation("o1", "c1", "工具原文", "引擎尾注");
        Message back = MessageJson.fromJson(MessageJson.toJson(m));
        assertEquals(2, back.parts().size());
        assertEquals(Part.Origin.TOOL, ((Part.Text) back.parts().get(0)).origin());
        assertEquals(Part.Origin.ENGINE, ((Part.Text) back.parts().get(1)).origin(),
                "往返后必须仍能区分工具原文与引擎文案，否则落库等于没标");
        assertEquals("工具原文", ((Part.Text) back.parts().get(0)).text());
    }

    @Test
    void legacyJson_withoutOriginField_deserializesAsUnlabeled() {
        // 旧库行：无 origin 键
        String legacy = "{\"id\":\"1\",\"role\":\"USER\",\"parts\":[{\"k\":\"text\",\"text\":\"旧数据\",\"synthetic\":false}]}";
        Message m = assertDoesNotThrow(() -> MessageJson.fromJson(legacy), "旧库行缺字段绝不能抛");
        Part.Text t = (Part.Text) m.parts().get(0);
        assertNull(t.origin(), "缺字段必须回落 null（未标注），而不是 HUMAN——后者会把工具输出误标成真人输入");
        assertEquals("旧数据", t.text());
    }

    @Test
    void unknownOriginValue_fallsBackToUnlabeled_notThrow() {
        // 前向兼容：新版本可能加 SUBAGENT2 之类的枚举值，旧版本读新库不能炸
        String future = "{\"id\":\"1\",\"role\":\"USER\",\"parts\":[{\"k\":\"text\",\"text\":\"x\",\"synthetic\":false,\"origin\":\"SOMETHING_NEW\"}]}";
        Message m = assertDoesNotThrow(() -> MessageJson.fromJson(future));
        assertNull(((Part.Text) m.parts().get(0)).origin());
    }

    @Test
    void unlabeledPart_doesNotEmitOriginKey() {
        Message m = new Message("1", Message.Role.USER, null, List.of(new Part.Text("x", false)), null, null, false, 1);
        String json = MessageJson.toJson(m);
        assertFalse(json.contains("\"origin\""), "未标注不写字段：避免污染既有 payload 形态与体积");
    }

    @Test
    void engineLabeledPart_emitsOriginKey_forFrontend() {
        Message m = Message.engineUser("i1", "提醒内容");
        assertTrue(MessageJson.toJson(m).contains("\"origin\":\"ENGINE\""),
                "前端按 origin 渲染提示条，字段必须在 toJson 输出里（history.js 不再匹配文案前缀）");
    }
}
