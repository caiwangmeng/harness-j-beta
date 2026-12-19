package dev.harnessj.engine;

import dev.harnessj.common.InjectionEvent;
import dev.harnessj.ctx.Ctx;
import dev.harnessj.event.EventBus;
import dev.harnessj.llm.MockLlmClient;
import dev.harnessj.permission.ApprovalManager;
import dev.harnessj.permission.DefaultPermissionEngine;
import dev.harnessj.permission.RuleSet;
import dev.harnessj.schema.LlmEvent;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.ModelLimit;
import dev.harnessj.schema.Part;
import dev.harnessj.store.SqliteSessionStore;
import dev.harnessj.store.SessionStore;
import dev.harnessj.tool.ToolRegistry;
import dev.harnessj.tool.Truncate;
import dev.harnessj.tool.builtin.BashTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 注入可辨识性必须<b>真的穿过 SQLite 落库</b>，不能只在内存实现里成立。
 *
 * <p>生产跑 {@code SqliteSessionStore}（appendEvent 是 SQL 写入、payload 是含中文与引号的 JSON），
 * 而姊妹测试 {@code InjectionProvenanceTest} 走内存实现。两者对 {@code origin} 与
 * {@code injection} 事件的存取若不一致，就会出现"内存测试全绿、线上查不到"的经典错位。
 * 本测试同时充当"重开库读回"的往返验证（origin 是新加字段，旧库行必须能读）。
 */
class InjectionSqlitePersistenceTest {

    @TempDir
    Path dir;

    private static final String FAILING = "{\"command\":\"ls /no-such-dir-probe-xyz\"}";

    private SqliteSessionStore openDb() {
        return new SqliteSessionStore(dir.resolve("h.db"));
    }

    private AgentEngine engine(MockLlmClient mock, SessionStore store) {
        EventBus bus = new EventBus();
        ToolRegistry reg = new ToolRegistry(new Truncate(dir.resolve(".harness")));
        reg.register(new BashTool());
        EngineConfig cfg = new EngineConfig("mock", new ModelLimit(200_000, 192_000, 8_000), dir,
                false, false, 0, 5_000L, false);
        return new AgentEngine(mock, reg, store,
                new DefaultPermissionEngine(RuleSet.yolo()), new ApprovalManager(bus), bus, cfg);
    }

    @Test
    void recoveryHint_andEvent_surviveSqliteRoundTrip() {
        try (SqliteSessionStore store = openDb()) {
            store.create("s1", dir.toString(), "mock");
            MockLlmClient mock = new MockLlmClient()
                    .then(new LlmEvent.ToolCallReady("c1", "bash", FAILING),
                            new LlmEvent.Finish(Message.FINISH_TOOL_CALLS, new Message.Usage(5, 2, 0, 0, 0)))
                    .then(new LlmEvent.TextStart(), new LlmEvent.TextDelta("收口"), new LlmEvent.TextEnd(),
                            new LlmEvent.Finish(Message.FINISH_STOP, new Message.Usage(6, 1, 0, 0, 0)));
            engine(mock, store).run(Ctx.background(), "s1", "列个不存在的目录");

            Message obs = store.messages("s1").stream()
                    .filter(m -> m.isObservation() && "c1".equals(m.toolCallId()))
                    .findFirst().orElseThrow();
            assertEquals(2, obs.parts().size(), "库中应为分列的两个 part");

            List<String> ev = store.recentEventPayloads("s1", InjectionEvent.TYPE, 10);
            assertFalse(ev.isEmpty(), "injection 事件必须落进 event 表");
            assertTrue(ev.get(0).contains("\"kind\":\"recovery\""), "kind 要可读回：" + ev);
            assertTrue(ev.get(0).contains(obs.id()), "targetMessageId 要能与 message 表对账：" + ev);
        }
    }

    /** 重开库读回：origin 字段与分列结构必须原样回来（新字段的旧库兼容 + 往返一致性）。 */
    @Test
    void origin_survivesReopen() {
        String obsId;
        try (SqliteSessionStore store = openDb()) {
            store.create("s1", dir.toString(), "mock");
            store.appendMessage("s1", Message.user("u1", "真人提问"));
            store.appendMessage("s1", Message.observation("o1", "c1", "工具原文 ERR_BASH_EXIT", "引擎提示"));
            store.appendMessage("s1", Message.engineUser("i1", "提醒"));
            obsId = "o1";
        }
        try (SqliteSessionStore reopened = openDb()) {
            Message obs = reopened.messages("s1").stream()
                    .filter(m -> obsId.equals(m.id())).findFirst().orElseThrow();
            assertEquals(Part.Origin.TOOL, ((Part.Text) obs.parts().get(0)).origin(), "重开后 TOOL 标注要还在");
            assertEquals(Part.Origin.ENGINE, ((Part.Text) obs.parts().get(1)).origin(), "重开后 ENGINE 标注要还在");
            assertFalse(obs.isHumanTurn());
            assertTrue(reopened.messages("s1").get(0).isHumanTurn(), "真人轮不受影响");
            Message reminder = reopened.messages("s1").stream()
                    .filter(m -> "i1".equals(m.id())).findFirst().orElseThrow();
            assertTrue(reminder.isEngineAuthored());
            assertFalse(reminder.isHumanTurn(), "重开后 reminder 仍不该占真人轮名额");
        }
    }

    /**
     * 旧库形态（parts 无 origin 键）必须能读回、且不抛——线上历史库里全是这种行。
     *
     * <p>用 2 参 {@code Part.Text} 构造即"修复前落库的形态"（写入侧刻意不输出 origin 键），
     * 因此这条链路覆盖的是真·旧数据：JSON 里没有该字段 → 读回 null。
     */
    @Test
    void legacyRows_withoutOrigin_readBackUnlabeled() {
        try (SqliteSessionStore store = openDb()) {
            store.create("s1", dir.toString(), "mock");
            Message legacy = new Message("legacy1", Message.Role.USER, null,
                    List.of(new Part.Text("旧数据", false)), null, null, false, 1);
            store.appendMessage("s1", legacy);
        }
        try (SqliteSessionStore reopened = openDb()) {
            Message m = reopened.messages("s1").stream()
                    .filter(x -> "legacy1".equals(x.id())).findFirst().orElseThrow();
            assertNull(((Part.Text) m.parts().get(0)).origin(), "旧行读回应为未标注");
            assertFalse(m.isEngineAuthored());
            assertTrue(m.isHumanTurn(), "旧行必须仍按真人轮算（否则历史会话的压缩视图会整体位移）");
        }
    }

    /** 未标注的 part 在<b>落库 JSON</b> 里确实没有 origin 键（写入侧省字段的承诺，别只写在注释里）。 */
    @Test
    void unlabeledPart_emitsNoOriginKey_inStoredJson() {
        Message legacy = new Message("legacy3", Message.Role.USER, null,
                List.of(new Part.Text("旧数据", false)), null, null, false, 1);
        String json = dev.harnessj.schema.MessageJson.toJson(legacy);
        assertFalse(json.contains("\"origin\""),
                "未标注不该输出该键（避免污染既有 payload 形态与体积）：" + json);

        Message labeled = Message.engineUser("e1", "提醒");
        String json2 = dev.harnessj.schema.MessageJson.toJson(labeled);
        assertTrue(json2.contains("\"origin\":\"ENGINE\""), "标注了就必须输出：" + json2);

        // 落库再读回，确认 sqlite 这条路也没把键丢掉/凭空造出来
        try (SqliteSessionStore store = openDb()) {
            store.create("s1", dir.toString(), "mock");
            store.appendMessage("s1", legacy);
            store.appendMessage("s1", labeled);
            List<Message> back = store.messages("s1");
            assertNull(((Part.Text) back.stream().filter(m -> "legacy3".equals(m.id()))
                    .findFirst().orElseThrow().parts().get(0)).origin());
            assertEquals(Part.Origin.ENGINE, ((Part.Text) back.stream().filter(m -> "e1".equals(m.id()))
                    .findFirst().orElseThrow().parts().get(0)).origin());
        }
    }
}
