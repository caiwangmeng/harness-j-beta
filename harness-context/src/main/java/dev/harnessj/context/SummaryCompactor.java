package dev.harnessj.context;

import dev.harnessj.ctx.Ctx;
import dev.harnessj.llm.LlmClient;
import dev.harnessj.llm.LlmException;
import dev.harnessj.schema.Ids;
import dev.harnessj.schema.LlmEvent;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.ModelLimit;
import dev.harnessj.schema.Part;
import dev.harnessj.store.SessionStore;
import dev.harnessj.store.Task;

import java.util.List;

/**
 * 压缩双轨之一：LLM 语义摘要轨（贵而语义强）。[JC F-24][OC compaction.ts:289-511]
 *
 * <p>顺序：切 tail（预算 clamp(2k..8k, usable*25)，以 user 消息为界）→ head 送 hidden
 * compaction agent 生成 summary（模板化 + previous-summary 增量合并）→ 落
 * [marker, summary, continue]。压不下 → 上抛 ContextOverflow 停机（明示不可救药）。
 */
public final class SummaryCompactor {

    private static final String SYSTEM = """
            你是上下文摘要引擎（anchored context summarization assistant）。把对话压缩为固定模板的进展纪要：
            ## Goal / ## Constraints & Preferences / ## Progress(Done|In Progress|Blocked) /
            ## Key Decisions / ## Next Steps / ## Critical Context / ## Relevant Files
            不复述对话、不提及压缩本身；给出下一步行动所需的全部锚点。中文输出。""";

    public interface CompactionService {
        void compact(Ctx ctx, String sessionId, Task.Compaction task) throws Exception;

        default void prune(String sessionId) {
        }
    }

    public static final class Llm implements CompactionService {

        private final LlmClient llm;
        private final SessionStore store;
        private final ModelLimit limit;
        private final String model;

        public Llm(LlmClient llm, SessionStore store, ModelLimit limit, String model) {
            this.llm = llm;
            this.store = store;
            this.limit = limit;
            this.model = model;
        }

        @Override
        public void compact(Ctx ctx, String sessionId, Task.Compaction task) throws Exception {
            List<Message> all = store.messages(sessionId);
            int usable = Math.max(8_000, (limit.context() > 0 ? limit.context() : 128_000)
                    - Math.min(20_000, limit.maxOutputTokens()));
            int tailBudget = Math.max(2_000, Math.min(8_000, usable / 4));

            // 1) 切 tail：以 user 消息为界，从新到旧累计不超预算。
            int tailStart = all.size();
            int acc = 0;
            for (int i = all.size() - 1; i >= 0; i--) {
                Message m = all.get(i);
                acc += m.text().length() / 4;
                if (m.role() == Message.Role.USER && !m.isObservation() && acc > tailBudget) {
                    tailStart = i + 1;
                    break;
                }
                if (acc > tailBudget) {
                    tailStart = i + 1;
                    break;
                }
            }
            StringBuilder head = new StringBuilder();
            String previousSummary = null;
            for (int i = 0; i < tailStart; i++) {
                Message m = all.get(i);
                if (m.summary()) previousSummary = m.text();
                for (Part p : m.parts()) {
                    if (p instanceof Part.Text t && !t.synthetic()) head.append("[").append(m.role()).append("] ").append(t.text()).append('\n');
                    else if (p instanceof Part.ToolCallPart tc) {
                        String out = tc.state() instanceof Part.ToolState.Completed c && c.output() != null
                                ? c.output().substring(0, Math.min(2000, c.output().length())) : "";
                        head.append("[tool ").append(tc.name()).append("] ").append(out).append('\n');
                    }
                }
            }

            // 2) 生成摘要（tools=null 的小黑屋；媒体/超长已在渲染里截断）。
            String userPrompt = previousSummary != null
                    ? "<previous-summary>\n" + previousSummary + "\n</previous-summary>\n\n以下是其后发生的对话，请增量合并出最新摘要（去除过时项）：\n" + tail(head, 60_000)
                    : "请为以下对话生成摘要：\n" + tail(head, 60_000);
            StringBuilder sb = new StringBuilder();
            try {
                llm.stream(ctx, new LlmClient.Request(model,
                        List.of(Message.system(Ids.next(), SYSTEM), Message.user(Ids.next(), userPrompt)),
                        List.of(), limit, LlmClient.Request.Options.defaults()),
                        ev -> {
                            if (ev instanceof LlmEvent.TextDelta td) sb.append(td.delta());
                        });
            } catch (LlmException.ContextOverflowError coe) {
                throw coe; // 不可救药：交引擎终止，勿静默降级。[OC compaction.ts:404-413]
            }

            // 3) 落 [marker, summary]，把 marker 置 completed 并记 tailStartId。
            String tailStartId = tailStart < all.size() ? all.get(tailStart).id() : null;
            Message marker = new Message(Ids.next(), Message.Role.USER, null,
                    List.of(new Part.Text("What did we do so far?", true),
                            new Part.CompactionTask(task.auto(), task.overflow(), false, tailStartId)),
                    null, null, false, System.currentTimeMillis());
            store.appendMessage(sessionId, marker);
            Message summaryMsg = new Message(Ids.next(), Message.Role.ASSISTANT, null,
                    List.of(new Part.Text(sb.toString(), false)), null, Message.FINISH_STOP, true,
                    System.currentTimeMillis());
            store.appendMessage(sessionId, summaryMsg);
            // marker completed=true（投影据此重排 [marker, summary, tail...]）。
            store.replaceMessage(sessionId, withCompleted(store.messages(sessionId), marker.id()));
            if (task.auto()) {
                store.appendMessage(sessionId, Message.user(Ids.next(), "（上下文已压缩）Continue if you have next steps."));
            }
        }

        private static Message withCompleted(List<Message> all, String id) {
            for (Message m : all) {
                if (m.id().equals(id)) {
                    List<Part> ps = m.parts().stream().map(p ->
                            p instanceof Part.CompactionTask ct
                                    ? new Part.CompactionTask(ct.auto(), ct.overflow(), true, ct.tailStartId())
                                    : p).toList();
                    return m.withParts(ps);
                }
            }
            return null;
        }

        private static String tail(StringBuilder sb, int max) {
            int len = sb.length();
            return len <= max ? sb.toString() : "…(前文过长已略)…" + sb.substring(len - max);
        }
    }

    /**
     * 压缩双轨之二：机械 Prune（免费而常态，正交于摘要）。循环退出后异步调用。
     * [OC compaction.ts:241-287]：倒序、跳过最近 2 个 user turn、保护最近 40k token、候选 >20k 才动手、只打标记。
     */
    public static void prune(SessionStore store, String sessionId) {
        final int PROTECT_TOKENS = 40_000, MIN_TOKENS = 20_000, SKIP_TURNS = 2;
        List<Message> all = store.messages(sessionId);
        int userTurns = 0, acc = 0;
        boolean hitSummary = false;
        for (int i = all.size() - 1; i >= 0 && !hitSummary; i--) {
            Message m = all.get(i);
            if (m.summary()) hitSummary = true;
            if (m.role() == Message.Role.USER && !m.isObservation()) userTurns++;
            if (userTurns <= SKIP_TURNS) continue;
            for (Part p : m.parts()) {
                if (p instanceof Part.ToolCallPart tc
                        && tc.state() instanceof Part.ToolState.Completed c
                        && c.compactedAt() == null && !tc.name().equals("read_skill") && c.output() != null) {
                    int est = c.output().length() / 4;
                    acc += est;
                    if (acc > PROTECT_TOKENS) {
                        store.updateToolState(sessionId, m.id(), tc.callId(),
                                new Part.ToolState.Completed(c.completedAt(), System.currentTimeMillis(), c.output()));
                    }
                }
            }
        }
    }
}
