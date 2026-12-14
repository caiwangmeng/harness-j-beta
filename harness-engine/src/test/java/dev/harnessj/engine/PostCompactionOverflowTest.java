package dev.harnessj.engine;

import dev.harnessj.common.EngineDefaults;
import dev.harnessj.ctx.Ctx;
import dev.harnessj.event.EventBus;
import dev.harnessj.llm.LlmClient;
import dev.harnessj.llm.LlmException;
import dev.harnessj.permission.ApprovalManager;
import dev.harnessj.permission.DefaultPermissionEngine;
import dev.harnessj.permission.RuleSet;
import dev.harnessj.schema.Ids;
import dev.harnessj.schema.LlmEvent;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.ModelLimit;
import dev.harnessj.schema.Part;
import dev.harnessj.schema.ToolDefinition;
import dev.harnessj.snapshot.SnapshotHook;
import dev.harnessj.store.InMemorySessionStore;
import dev.harnessj.store.SessionStore;
import dev.harnessj.store.Task;
import dev.harnessj.tool.BaseTool;
import dev.harnessj.tool.ToolOutput;
import dev.harnessj.tool.ToolRegistry;
import dev.harnessj.tool.Truncate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 压缩后紧接超大生成：摘要 usage=null 使发送前预检跳过（设计守卫），真实请求若仍贴线由 Provider
 * 抛 ContextOverflowError，引擎必须优雅停机（llm_error 停止原因 + 不重试、不裸崩、不重复压缩）。
 */
class PostCompactionOverflowTest {

    @TempDir
    Path dir;

    /** 第一次回工具调用把增量顶过线；第二次（压缩后）直接抛 ContextOverflow。 */
    private static final class OverflowOnSecond implements LlmClient {
        int calls = 0;

        @Override
        public void stream(Ctx ctx, Request req, LlmEventHandler handler) throws LlmException {
            calls++;
            if (calls == 1) {
                handler.onEvent(new LlmEvent.ToolCallReady("c1", "blob", "{}"));
                handler.onEvent(new LlmEvent.Finish(Message.FINISH_TOOL_CALLS, new Message.Usage(8_500, 10, 0, 0, 0)));
            } else {
                throw new LlmException.ContextOverflowError("prompt too large even after compaction");
            }
        }
    }

    /** 假摘要轨：落 marker+summary，但 tailStartId 指向首条 user → 整段历史保留（模拟巨型尾无法再压）。 */
    private static final class KeepTailCompaction implements dev.harnessj.context.SummaryCompactor.CompactionService {
        int calls = 0;
        SessionStore store;

        @Override
        public void compact(Ctx ctx, String sessionId, Task.Compaction task) {
            calls++;
            String firstId = store.messages(sessionId).get(0).id();
            store.appendMessage(sessionId, new Message(Ids.next(), Message.Role.USER, null,
                    List.of(new Part.Text("marker", true),
                            new Part.CompactionTask(task.auto(), task.overflow(), true, firstId)),
                    null, null, false, System.currentTimeMillis()));
            store.appendMessage(sessionId, new Message(Ids.next(), Message.Role.ASSISTANT, null,
                    List.of(new Part.Text("summary", false)), null, Message.FINISH_STOP, true,
                    System.currentTimeMillis()));
            if (task.auto()) store.appendMessage(sessionId, Message.user(Ids.next(), "continue"));
        }
    }

    private static final class BlobTool implements BaseTool {
        public String name() {
            return "blob";
        }

        public boolean readOnly() {
            return true;
        }

        public ToolDefinition definition() {
            return new ToolDefinition(name(), "big", "{\"type\":\"object\"}");
        }

        public ToolOutput execute(Context ctx) {
            return ToolOutput.ok("x".repeat(3_000));
        }
    }

    @Test
    void 压缩后仍溢出_优雅停机不裸崩不重复压缩() {
        SessionStore store = new InMemorySessionStore();
        store.create("s1", dir.toString(), "mock");
        ModelLimit limit = new ModelLimit(12_000, 0, 2_000);   // usable=10000
        OverflowOnSecond llm = new OverflowOnSecond();
        KeepTailCompaction svc = new KeepTailCompaction();
        svc.store = store;

        EventBus bus = new EventBus();
        ToolRegistry reg = new ToolRegistry(new Truncate(dir.resolve(".harness")));
        reg.register(new BlobTool());
        // threshold=0 纯 reserved 口径；prune 关闭避免干扰；auto=true。
        EngineConfig.Compaction cmp = new EngineConfig.Compaction(true, 0, 0, false, 0.0, 0,
                0.10, 0.20, 0, 0, 0.30, 2, 0.2);
        EngineConfig cfg = new EngineConfig("mock", limit, dir, false, false, 6, 1_000L, false, cmp);
        AgentEngine engine = new AgentEngine(llm, reg, store, new DefaultPermissionEngine(RuleSet.yolo()),
                new ApprovalManager(bus), bus, cfg, SnapshotHook.noop(), svc);

        AgentEngine.RunResult r = engine.run(Ctx.background(), "s1", "来个大输出");

        assertTrue(r.stopReason().startsWith(EngineDefaults.DEF_STOP_LLM_ERROR_PREFIX),
                "应以 llm_error 优雅停机，实际: " + r.stopReason());
        assertEquals(1, svc.calls, "压缩只触发一次，压缩后不得再重复压缩");
        assertEquals(2, llm.calls, "ContextOverflow 永不重试：仅 turn1 + 压缩后一次真实请求");
        assertTrue(store.messages("s1").stream().anyMatch(Message::summary), "摘要消息已落库");
    }
}