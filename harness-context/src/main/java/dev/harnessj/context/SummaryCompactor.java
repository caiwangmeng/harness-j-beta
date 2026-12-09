package dev.harnessj.context;

import dev.harnessj.common.ContextDefaults;
import dev.harnessj.common.EngineDefaults;
import dev.harnessj.common.ToolNames;
import dev.harnessj.common.prompts.SummaryPrompts;
import dev.harnessj.ctx.Ctx;
import dev.harnessj.llm.LlmClient;
import dev.harnessj.llm.LlmException;
import dev.harnessj.schema.*;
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

    private static final String SYSTEM = SummaryPrompts.SYSTEM;

    /**
     * 压缩双轨之二：机械 Prune（免费而常态，正交于摘要）。循环退出后异步调用。
     * [OC compaction.ts:241-287]：倒序、跳过最近 2 个 user turn、保护最近 40k token、候选 >20k 才动手、只打标记。
     */
    public static void prune(SessionStore store, String sessionId) {
        prune(store, sessionId, ContextDefaults.DEF_PRUNE_PROTECT_TOKENS);
    }

    /**
     * @param protectTokens 最近保护区（harness.json 的 compaction.preserve_recent_tokens）
     */
    public static void prune(SessionStore store, String sessionId, int protectTokens) {
        final int PROTECT_TOKENS = protectTokens > 0 ? protectTokens : ContextDefaults.DEF_PRUNE_PROTECT_TOKENS,
                MIN_TOKENS = ContextDefaults.DEF_PRUNE_MIN_TOKENS,
                SKIP_TURNS = ContextDefaults.DEF_PRUNE_SKIP_TURNS;
        List<Message> all = store.messages(sessionId);
        double ratio = currentRatio(store, sessionId);   // tail/prune 预算用无余量原值
        int userTurns = 0, acc = 0;
        boolean hitSummary = false;
        for (int i = all.size() - 1; i >= 0 && !hitSummary; i--) {
            Message m = all.get(i);
            if (m.summary()) hitSummary = true;
            if (m.role() == Message.Role.USER && !m.isObservation()) userTurns++;
            if (userTurns <= SKIP_TURNS) continue;
            for (Part p : m.parts()) {
                if (p instanceof Part.ToolCallPart tc
                        && tc.state() instanceof Part.ToolState.Completed c && c.compactedAt() == null
                        && !tc.name().equals(ToolNames.READ_SKILL) && c.output() != null) {
                    int est = TokenRatioEstimator.tokensOf(c.output().length(), ratio);
                    acc += est;
                    if (acc > PROTECT_TOKENS) {
                        store.updateToolState(sessionId, m.id(), tc.callId(),
                                new Part.ToolState.Completed(c.completedAt(), System.currentTimeMillis(), c.output()));
                    }
                }
            }
        }
    }

    public interface CompactionService {
        void compact(Ctx ctx, String sessionId, Task.Compaction task) throws Exception;

        default void prune(String sessionId) {
        }
    }

    /**
     * 读取本会话当前的 chars→tokens 密度（无余量原值）；未采样过则回落冷启动。
     */
    private static double currentRatio(SessionStore store, String sessionId) {
        double[] st = store.loadRatioState(sessionId);
        return st == null ? TokenRatioEstimator.coldStart().ratio()
                : TokenRatioEstimator.ratioOf(st[0], st[1]);
    }

    public static final class Llm implements CompactionService {

        private final LlmClient llm;
        private final SessionStore store;
        private final ModelLimit limit;
        private final String model;
        private final int reservedTokens;
        private final int protectLastN;

        public Llm(LlmClient llm, SessionStore store, ModelLimit limit, String model) {
            this(llm, store, limit, model, 0, 0);
        }

        public Llm(LlmClient llm, SessionStore store, ModelLimit limit, String model, int reservedTokens) {
            this(llm, store, limit, model, reservedTokens, 0);
        }

        /**
         * @param reservedTokens compaction.reserved（溢出/摘要预算的预留空间），&lt;=0 用默认口径
         * @param protectLastN   compaction.protect_last_n（尾部保护条数下限），&lt;=0 纯按 token 预算切尾
         */
        public Llm(LlmClient llm, SessionStore store, ModelLimit limit, String model, int reservedTokens,
                   int protectLastN) {
            this.llm = llm;
            this.store = store;
            this.limit = limit;
            this.model = model;
            this.reservedTokens = reservedTokens;
            this.protectLastN = protectLastN;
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
            return len <= max ? sb.toString() : SummaryPrompts.OMITTED_PREFIX_MARK + sb.substring(len - max);
        }

        /**
         * 切点边界对齐：tailStart 必须是某轮 user 消息的起点（非 observation），否则回退到最近的安全起点，
         * 把整段 assistant.tool_call + 其 observation 一并划入尾部，避免拆对。0 与 size 原样返回。
         */
        static int alignBoundary(List<Message> all, int idx) {
            int i = Math.max(0, Math.min(idx, all.size()));
            while (i > 0 && i < all.size()) {
                Message m = all.get(i);
                if (m.role() == Message.Role.USER && !m.isObservation()) return i;
                i--;
            }
            return i;
        }

        @Override
        public void compact(Ctx ctx, String sessionId, Task.Compaction task) throws Exception {
            List<Message> all = store.messages(sessionId);
            int reserved = reservedTokens > 0 ? reservedTokens
                    : Math.min(EngineDefaults.DEF_RESERVED_OUTPUT_TOKENS, limit.maxOutputTokens());
            int usable = Math.max(ContextDefaults.DEF_SUMMARY_USABLE_MIN_TOKENS,
                    (limit.context() > 0 ? limit.context() : EngineDefaults.DEF_FALLBACK_CONTEXT_WINDOW) - reserved);
            int tailBudget = Math.max(ContextDefaults.DEF_TAIL_BUDGET_MIN,
                    Math.min(ContextDefaults.DEF_TAIL_BUDGET_MAX, usable / ContextDefaults.DEF_TAIL_BUDGET_DIVISOR));

            // 1) 切 tail：以 user 消息为界，从新到旧累计不超预算（换算用无余量动态密度）。
            double ratio = currentRatio(store, sessionId);
            int tailStart = all.size();
            int acc = 0;
            for (int i = all.size() - 1; i >= 0; i--) {
                Message m = all.get(i);
                acc += TokenRatioEstimator.tokensOf(m.text().length(), ratio);
                if (m.role() == Message.Role.USER && !m.isObservation() && acc > tailBudget) {
                    tailStart = i + 1;
                    break;
                }
                if (acc > tailBudget) {
                    tailStart = i + 1;
                    break;
                }
            }
            // 尾部保护兜底：token 预算切出的尾巴不足 protect_last_n 条时，回退到至少保护 N 条；
            // 再沿边界对齐回退，确保切点不落在 tool_call↔observation 之间（否则拆开配对致 API 格式错误）。
            if (protectLastN > 0) {
                tailStart = Math.min(tailStart, all.size() - protectLastN);
            }
            tailStart = alignBoundary(all, tailStart);
            StringBuilder head = new StringBuilder();
            String previousSummary = null;
            for (int i = 0; i < tailStart; i++) {
                Message m = all.get(i);
                if (m.summary()) previousSummary = m.text();
                for (Part p : m.parts()) {
                    if (p instanceof Part.Text t && !t.synthetic())
                        head.append("[").append(m.role()).append("] ").append(t.text()).append('\n');
                    else if (p instanceof Part.ToolCallPart tc) {
                        String out = tc.state() instanceof Part.ToolState.Completed c && c.output() != null
                                ? c.output().substring(0, Math.min(ContextDefaults.DEF_SUMMARY_TOOL_SAMPLE_CHARS, c.output().length())) : "";
                        head.append("[tool ").append(tc.name()).append("] ").append(out).append('\n');
                    }
                }
            }

            // 2) 生成摘要（tools=null 的小黑屋；媒体/超长已在渲染里截断）。
            int headMax = ContextDefaults.DEF_SUMMARY_HEAD_MAX_CHARS;
            String userPrompt = previousSummary != null
                    ? SummaryPrompts.PREV_SUMMARY_OPEN + previousSummary + SummaryPrompts.PREV_SUMMARY_CLOSE_AND_instr + tail(head, headMax)
                    : SummaryPrompts.FIRST_SUMMARY_INSTRUCTION + tail(head, headMax);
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
                    List.of(new Part.Text(SummaryPrompts.COMPACTION_MARKER, true),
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
                store.appendMessage(sessionId, Message.user(Ids.next(), SummaryPrompts.COMPACT_CONTINUE));
            }
        }
    }
}
