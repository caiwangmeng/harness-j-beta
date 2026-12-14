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
    private static final dev.harnessj.log.Log log = dev.harnessj.log.Logs.get("dev.harnessj.compaction");

    /**
     * 压缩双轨之二：机械 Prune（免费而常态，正交于摘要）。循环退出后异步调用。
     * [OC compaction.ts:241-287]：倒序、跳过最近 skipTurns 个 user turn、保护最近 protectTokens、候选 >20k 才动手、只打标记。
     *
     * @param protectTokens 最近保护区（引擎按 usable×prune_protect_ratio 计算后传入，P1-3）；&lt;=0 回退内置默认
     * @param skipTurns     跳过最近 N 个 user turn 不剪（与视图轨 {@code view_protect_turns} 对齐，P1-4）；&lt;=0 回退内置默认
     * @return 实际打标（pruned）的工具输出数
     */
    public static int prune(SessionStore store, String sessionId, int protectTokens, int skipTurns) {
        final int PROTECT_TOKENS = protectTokens > 0 ? protectTokens : ContextDefaults.DEF_PRUNE_PROTECT_TOKENS,
                MIN_TOKENS = ContextDefaults.DEF_PRUNE_MIN_TOKENS,
                SKIP_TURNS = skipTurns > 0 ? skipTurns : ContextDefaults.DEF_PRUNE_SKIP_TURNS;
        List<Message> all = store.messages(sessionId);
        double ratio = currentRatio(store, sessionId);   // tail/prune 预算用无余量原值

        // Phase 1：倒序收集候选（跳过最近 skipTurns 个 user 轮；遇 summary 停）。轮定义三轨统一：USER 且非 observation。
        int userTurns = 0;
        long total = 0;
        List<Object[]> cand = new java.util.ArrayList<>();   // [Message m, Part.ToolCallPart tc, int est]
        for (int i = all.size() - 1; i >= 0; i--) {
            Message m = all.get(i);
            if (m.summary()) break;
            if (m.role() == Message.Role.USER && !m.isObservation()) userTurns++;
            if (userTurns <= SKIP_TURNS) continue;
            for (Part p : m.parts()) {
                if (p instanceof Part.ToolCallPart tc
                        && tc.state() instanceof Part.ToolState.Completed c && c.compactedAt() == null
                        && !tc.name().equals(ToolNames.READ_SKILL) && c.output() != null) {
                    int est = TokenRatioEstimator.tokensOf(c.output().length(), ratio);
                    total += est;
                    cand.add(new Object[]{m, tc, est});
                }
            }
        }
        // 候选总量 < MIN_TOKENS：不值得动手（"prune 常态化只压可压部分"，即文档所称"候选>20k才动手"那道闸）。
        if (total <= MIN_TOKENS) {
            log.session(sessionId).debug("prune 候选不足 totalTokens={} <= minTokens={}", total, MIN_TOKENS);
            return 0;
        }

        // Phase 2：cand 从新到旧，先保护最近 PROTECT_TOKENS，其余打 compactedAt 标记（只标记不删文）。
        int acc = 0, pruned = 0;
        for (Object[] e : cand) {
            acc += (int) e[2];
            if (acc <= PROTECT_TOKENS) continue;          // 仍在保护区
            Message m = (Message) e[0];
            Part.ToolCallPart tc = (Part.ToolCallPart) e[1];
            Part.ToolState.Completed c = (Part.ToolState.Completed) tc.state();
            store.updateToolState(sessionId, m.id(), tc.callId(),
                    new Part.ToolState.Completed(c.completedAt(), System.currentTimeMillis(), c.output()));
            pruned++;
        }
        log.session(sessionId).info("prune 打标 prunedOutputs={} candTokens={} protectTokens={} ratio={}",
                pruned, total, PROTECT_TOKENS, ratio);
        return pruned;
    }

    public interface CompactionService {
        void compact(Ctx ctx, String sessionId, Task.Compaction task) throws Exception;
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
        private final int protectLastTurns;
        private final double tailBudgetRatio;
        private final double tailCeilingRatio;
        private final int tailBudgetTokens;
        private final int tailCeilingTokens;

        public Llm(LlmClient llm, SessionStore store, ModelLimit limit, String model) {
            this(llm, store, limit, model, 0, ContextDefaults.DEF_COMPACTION_PROTECT_LAST_TURNS,
                    ContextDefaults.DEF_TAIL_BUDGET_RATIO, ContextDefaults.DEF_TAIL_CEILING_RATIO, 0, 0);
        }

        public Llm(LlmClient llm, SessionStore store, ModelLimit limit, String model, int reservedTokens) {
            this(llm, store, limit, model, reservedTokens, ContextDefaults.DEF_COMPACTION_PROTECT_LAST_TURNS,
                    ContextDefaults.DEF_TAIL_BUDGET_RATIO, ContextDefaults.DEF_TAIL_CEILING_RATIO, 0, 0);
        }

        /**
         * @param reservedTokens    compaction.reserved（溢出/摘要预算的预留空间），&lt;=0 用默认口径
         * @param protectLastTurns  compaction.protect_last_turns（尾部保护轮数 floor），&lt;=0 纯按 token 预算切尾
         * @param tailBudgetRatio   tail 软目标 = usable×该比例（compaction.tail_budget_ratio）
         * @param tailCeilingRatio  tail 上限 ceiling = usable×该比例（compaction.tail_ceiling_ratio）
         * @param tailBudgetTokens  &gt;0 时覆盖比例，tailBudget 取该绝对 token 值
         * @param tailCeilingTokens &gt;0 时覆盖比例，ceiling 取该绝对 token 值
         */
        public Llm(LlmClient llm, SessionStore store, ModelLimit limit, String model, int reservedTokens,
                   int protectLastTurns, double tailBudgetRatio, double tailCeilingRatio,
                   int tailBudgetTokens, int tailCeilingTokens) {
            this.llm = llm;
            this.store = store;
            this.limit = limit;
            this.model = model;
            this.reservedTokens = reservedTokens;
            this.protectLastTurns = protectLastTurns;
            this.tailBudgetRatio = tailBudgetRatio;
            this.tailCeilingRatio = tailCeilingRatio;
            this.tailBudgetTokens = tailBudgetTokens;
            this.tailCeilingTokens = tailCeilingTokens;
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

        /**
         * 由 usable 推导 tail 软目标预算与 ceiling：
         * <ul>
         *   <li>budget = absOverride&gt;0 ? abs : max(DEF_TAIL_BUDGET_MIN, ceil(usable×ratio))，夹到 ≤usable。</li>
         *   <li>ceiling = absOverride&gt;0 ? abs : ceil(usable×ratio)，夹到 [budget, usable]。</li>
         * </ul>
         * 返回 int[]{tailBudget, tailCeiling}，满足不变式 {@code 1 ≤ tailBudget ≤ tailCeiling ≤ usable}。
         */
        static int[] resolveTailBudgets(int usable, double budgetRatio, double ceilingRatio,
                                        int budgetTokens, int ceilingTokens) {
            int u = Math.max(1, usable);
            int budget = budgetTokens > 0 ? budgetTokens
                    : Math.max(ContextDefaults.DEF_TAIL_BUDGET_MIN, (int) Math.ceil(u * budgetRatio));
            budget = Math.min(budget, u);
            int ceiling = ceilingTokens > 0 ? ceilingTokens : (int) Math.ceil(u * ceilingRatio);
            ceiling = Math.max(budget, Math.min(ceiling, u));   // 保证 tailBudget ≤ ceiling ≤ usable
            return new int[]{budget, ceiling};
        }

        /**
         * 计算尾部保护区起点下标（tail 区间 = [返回值, size)，head = [0, 返回值)）。**全程以「轮」为粒度**，
         * 返回值必落在某个 user 轮起点（非 observation），故天然不会拆 tool_call↔observation 对。
         *
         * <p>保护区大小 = {@code max(tokenBudget, min(lastNturns, ceiling))}：
         * <ul>
         *   <li>tokenBudget：从最后一轮起向前整轮累加、最多不超预算（保底 1 轮）。</li>
         *   <li>lastNturns：最近 N 轮的起点，作为 floor 兜底，≥1 即消灭「单条巨型消息→尾部清零」。</li>
         *   <li>ceiling：floor 撑出的保护区若超 ceiling，按整轮向前回缩，防「N 个巨型 turn」把保护撑爆。</li>
         * </ul>
         * ratio 为无余量 chars→tokens 密度。
         */
        static int resolveTailStart(List<Message> all, double ratio, int tokenBudget, int ceiling, int protectLastTurns) {
            int n = all.size();
            if (n == 0) return 0;
            List<Integer> starts = turnStarts(all);            // 升序：每轮（user 非 observation）起点
            if (starts.isEmpty()) return alignBoundary(all, n); // 无 user 轮（罕见）：全入 head 不保护
            int last = starts.size() - 1;
            int lastTurn = starts.get(last);

            // byBudget：从最后一轮向前整轮累加，最多不超 tokenBudget（最后一轮无条件保留）。
            int byBudget = lastTurn;
            int acc = regionTokens(all, ratio, lastTurn, n);
            for (int t = last - 1; t >= 0; t--) {
                int s = starts.get(t), e = starts.get(t + 1);
                int turnTok = regionTokens(all, ratio, s, e);
                if (acc + turnTok > tokenBudget) break;
                acc += turnTok;
                byBudget = s;
            }

            int start = byBudget;
            if (protectLastTurns > 0) {
                int pos = Math.max(0, starts.size() - protectLastTurns);
                int byTurns = starts.get(pos);
                int ceil = ceiling > 0 ? ceiling : Integer.MAX_VALUE;
                while (byTurns < lastTurn && regionTokens(all, ratio, byTurns, n) > ceil) {
                    byTurns = starts.get(++pos);              // 整轮回缩，绝不回落到 lastTurn 之下
                }
                start = Math.min(byBudget, byTurns);          // 更小下标＝更大保护区＝max(预算, 轮数兜底)
            }
            return start;                                      // 已是轮起点，无需再对齐
        }

        /**
         * 升序收集每轮起点：role==USER 且非 observation 的消息下标。
         */
        private static List<Integer> turnStarts(List<Message> all) {
            List<Integer> out = new java.util.ArrayList<>();
            for (int i = 0; i < all.size(); i++) {
                Message m = all.get(i);
                if (m.role() == Message.Role.USER && !m.isObservation()) out.add(i);
            }
            return out;
        }

        private static int regionTokens(List<Message> all, double ratio, int from, int to) {
            int acc = 0;
            for (int i = from; i < to; i++)
                acc += TokenRatioEstimator.tokensOf(all.get(i).text().length(), ratio);
            return acc;
        }

        @Override
        public void compact(Ctx ctx, String sessionId, Task.Compaction task) throws Exception {
            List<Message> all = store.messages(sessionId);
            int reserved = reservedTokens > 0 ? reservedTokens
                    : Math.min(EngineDefaults.DEF_RESERVED_OUTPUT_TOKENS, limit.maxOutputTokens());
            int usable = Math.max(ContextDefaults.DEF_SUMMARY_USABLE_MIN_TOKENS,
                    (limit.context() > 0 ? limit.context() : EngineDefaults.DEF_FALLBACK_CONTEXT_WINDOW) - reserved);
            // tail 预算（软目标）与 ceiling（上限）：默认按 usable 比例自适应，绝对值(&gt;0)覆盖，并守住
            // 不变式 tailBudget ≤ ceiling ≤ usable。
            int[] tailPair = resolveTailBudgets(usable, tailBudgetRatio, tailCeilingRatio, tailBudgetTokens, tailCeilingTokens);
            int tailBudget = tailPair[0], tailCeiling = tailPair[1];

            // 1) 切 tail：保护区 = max(token预算, min(最近N轮, ceiling))，整轮对齐，绝不拆 tool↔observation 对。
            double ratio = currentRatio(store, sessionId);
            int tailStart = resolveTailStart(all, ratio, tailBudget, tailCeiling, protectLastTurns);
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
            long t0 = System.nanoTime();
            try {
                llm.stream(ctx, new LlmClient.Request(model,
                                List.of(Message.system(Ids.next(), SYSTEM), Message.user(Ids.next(), userPrompt)),
                                List.of(), limit, LlmClient.Request.Options.defaults()),
                        ev -> {
                            if (ev instanceof LlmEvent.TextDelta td) sb.append(td.delta());
                        });
            } catch (LlmException.ContextOverflowError coe) {
                log.session(sessionId).error("摘要自身溢出（head 太大且 tail 保护不足）：headChars={} usable={} → 交引擎终止",
                        head.length(), usable);
                throw coe; // 不可救药：交引擎终止，勿静默降级。[OC compaction.ts:404-413]
            } catch (RuntimeException e) {
                log.session(sessionId).warn(e, "摘要模型调用失败 model={} headChars={}", model, head.length());
                throw e;
            }
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            if (ms > 2000) {
                log.session(sessionId).warn("摘要模型偏慢 ms={} model={}（small_model 未配置时用的是主模型）", ms, model);
            } else {
                log.session(sessionId).debug("摘要模型返回 ms={} summaryChars={}", ms, sb.length());
            }

            log.session(sessionId).info("summary tailStart={}/{} tailBudget={} ceiling={} protectTurns={} "
                            + "headChars={} reusePrevSummary={} ratio={} usable={}",
                    tailStart, all.size(), tailBudget, tailCeiling, protectLastTurns, head.length(),
                    previousSummary != null, ratio, usable);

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
