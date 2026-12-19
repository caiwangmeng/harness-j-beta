package dev.harnessj.llm.provider;

import dev.harnessj.llm.LlmClient.Request;
import dev.harnessj.llm.LlmClient;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.ModelLimit;
import dev.harnessj.schema.Part;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 引擎注入必须<b>真的发给模型</b>，同时来源在库里可判别。
 *
 * <p>守的是最阴的一类回归：{@code Message.text()} 只拼非 synthetic 的 part，
 * 一旦有人图省事给 reminder / 续跑提示打上 {@code synthetic=true}，
 * 它就静默地从请求体里消失——防死循环失灵、压缩后不再续跑，
 * 而且<b>不报错、不留日志</b>，只在事后表现为"引擎怎么又不听话了"。
 * 见 引擎注入治理-评审与定级-20261219.md 副作用 S2。
 *
 * <p>这里用真实 {@code buildBody}（而非只测 text()），因为剔除可能发生在渲染层任何一处。
 */
class EngineInjectionReachesBodyTest {

    private static final String REMINDER = "[harness-j 防死循环提醒] 别再重试同一调用";
    private static final String CONTINUE = "（上下文已压缩）请继续";
    private static final String TOOL_RAW = "执行报错 (ERR_BASH_EXIT): exit=1";
    private static final String HINT = "[harness-j 排障提示] 修正参数后重试";

    private static Request req(Message... ms) {
        return new Request("mock", List.of(ms), List.of(), new ModelLimit(200_000, 192_000, 8_000),
                LlmClient.Request.Options.defaults());
    }

    private static OpenAICompatClient client() {
        return new OpenAICompatClient("http://localhost:1", "k");
    }

    @Test
    void reminderMessage_stillReachesUserContent() {
        JsonNode messages = client().buildBody(req(Message.engineUser("i1", REMINDER))).path("messages");
        String dumped = messages.toString();
        assertTrue(dumped.contains("防死循环提醒"),
                "reminder 必须出现在请求体里（被打成 synthetic 就会静默消失）：" + dumped);
        assertTrue(dumped.contains("\"role\":\"user\""), "引擎注入仍以 USER 角色回放（API 无引擎角色）");
    }

    @Test
    void compactionContinue_stillReachesBody() {
        String dumped = client().buildBody(req(Message.engineUser("i2", CONTINUE))).path("messages").toString();
        assertTrue(dumped.contains("上下文已压缩"), "续跑提示丢了会导致压缩后不再推进：" + dumped);
    }

    /** 拆分后的 observation：工具原文与引擎提示<b>都要</b>发给模型，且原文不被改写。 */
    @Test
    void splitObservation_carriesRawTextAndHintInOrder() {
        Message obs = Message.observation("o1", "c1", TOOL_RAW, HINT);
        Message assist = new Message("a1", Message.Role.ASSISTANT, null,
                List.of(new Part.ToolCallPart("c1", "bash", "{\"command\":\"x\"}",
                        // compactedAt 必须为 null：非 null 会被 HistoryFlattener 渲染成 PRUNED 占位符
                        new Part.ToolState.Completed(1L, null, TOOL_RAW))),
                null, Message.FINISH_TOOL_CALLS, false, 1);

        JsonNode messages = client().buildBody(req(assist, obs)).path("messages");
        JsonNode toolMsg = null;
        for (JsonNode n : messages) if ("tool".equals(n.path("role").asText())) toolMsg = n;
        assertNotNull(toolMsg, "observation 必须渲染成 role=tool");

        String content = toolMsg.path("content").asText();
        assertTrue(content.contains("ERR_BASH_EXIT"), "工具原文必须在（不可信数据也要给模型看）：" + content);
        assertTrue(content.contains("排障提示"), "引擎提示也必须在，否则救援注入等于没做：" + content);
        assertTrue(content.indexOf("ERR_BASH_EXIT") < content.indexOf("排障提示"),
                "顺序必须是[工具原文, 引擎提示]，与 part 顺序一致：" + content);
        // 原文段必须字节级原样地排在最前：标签只在引擎段出现一次
        assertTrue(content.startsWith(TOOL_RAW),
                "工具原文必须一字不改地开头（没被拼进/替换掉）：" + content);
        assertEquals(1, content.split("\\[harness-j ", -1).length - 1,
                "标签只能出现一次（引擎段自带），否则说明提示被重复拼接：" + content);
    }

    @Test
    void unmarkedEnginePart_isStillSent_soLegacyBehaviorUnchanged() {
        // 旧库行没有 origin：必须照旧发送，本次改动不得让历史会话的注入突然消失
        Message legacy = new Message("l1", Message.Role.USER, null,
                List.of(new Part.Text(REMINDER, false)), null, null, false, 1);
        String dumped = client().buildBody(req(legacy)).path("messages").toString();
        assertTrue(dumped.contains("防死循环提醒"), "未标注 part 的行为必须与加分量前一致：" + dumped);
    }

    @Test
    void syntheticPart_isStillExcluded_soMarkerSemanticsPreserved() {
        // 反向守：synthetic=true 仍必须被剔除（压缩 marker 靠它不进请求体）
        Message marker = new Message("k1", Message.Role.USER, null,
                List.of(new Part.Text("_marker_", true, Part.Origin.ENGINE)), null, null, false, 1);
        String dumped = client().buildBody(req(marker)).path("messages").toString();
        assertFalse(dumped.contains("_marker_"), "synthetic 的剔除能力不能被 origin 改动带丢：" + dumped);
    }
}
