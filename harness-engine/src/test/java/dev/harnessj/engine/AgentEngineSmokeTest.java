package dev.harnessj.engine;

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
import dev.harnessj.store.InMemorySessionStore;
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
 * 端到端验证 Main Loop：工具调用 → Observation 回填 → 收尾文本 → 自然退出。[JC F-01]
 */
class AgentEngineSmokeTest {

    @TempDir
    Path dir;

    @Test
    void oneToolCallThenFinish() {
        EventBus bus = new EventBus();
        SessionStore store = new InMemorySessionStore();
        store.create("s1", dir.toString(), "mock");

        MockLlmClient mock = new MockLlmClient()
                .then(new LlmEvent.ToolCallReady("c1", "bash", "{\"command\":\"echo harness-j engine up\"}"),
                        new LlmEvent.Finish(Message.FINISH_TOOL_CALLS, new Message.Usage(5, 2, 0, 0, 0)))
                .then(new LlmEvent.TextStart(), new LlmEvent.TextDelta("完成"), new LlmEvent.TextEnd(),
                        new LlmEvent.Finish(Message.FINISH_STOP, new Message.Usage(6, 1, 0, 0, 0)));

        ToolRegistry reg = new ToolRegistry(new Truncate(dir.resolve(".harness")));
        reg.register(new BashTool());

        EngineConfig cfg = new EngineConfig("mock", new ModelLimit(200_000, 0, 8_000), dir,
                false, false, 0, 5_000L, false);
        AgentEngine engine = new AgentEngine(mock, reg, store,
                new DefaultPermissionEngine(RuleSet.yolo()), new ApprovalManager(bus), bus, cfg);

        AgentEngine.RunResult r = engine.run(Ctx.background(), "s1", "跑个 echo");

        assertEquals("natural", r.stopReason(), "应自然结束，实际=" + r.stopReason());
        List<Message> hist = store.messages("s1");

        // user → assistant(bash toolcall, completed) → observation → assistant(stop,text=完成)
        boolean hasToolCallCompleted = hist.stream()
                .filter(m -> m.role() == Message.Role.ASSISTANT)
                .anyMatch(m -> m.toolCalls().stream().anyMatch(t ->
                        t.name().equals("bash") && t.state() instanceof Part.ToolState.Completed c
                                && c.output().contains("harness-j engine up")));
        assertTrue(hasToolCallCompleted, "工具输出应回填到 completed state");

        boolean hasObservation = hist.stream().anyMatch(m -> m.isObservation() && m.toolCallId().equals("c1"));
        assertTrue(hasObservation, "ToolCall↔ToolResult 必须成对连续");

        // 最后一轮小黑屋不应再带工具；模型请求里 toolless 至少出现一次（thinking 关闭则无）
        assertFalse(hist.isEmpty());
    }
}
