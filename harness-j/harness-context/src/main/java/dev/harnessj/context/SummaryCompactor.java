package dev.harnessj.context;

import dev.harnessj.common.ContextDefaults;
import dev.harnessj.common.EngineDefaults;
import dev.harnessj.common.InjectionEvent;
import dev.harnessj.common.ToolNames;
import dev.harnessj.common.prompts.SummaryPrompts;
import dev.harnessj.ctx.Ctx;
import dev.harnessj.llm.HistoryFlattener;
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
 *
 * <p>tail 切点与 head 构建一律作用于 {@code HistoryFlattener.normalize} 后的视图（与真实 body 同源）：
 * 已 prune 的 observation 按占位符计量/入 head，避免尾部保护被高估压缩、摘要分析模型看不到的全文。
 * head 同时收录工具调用 arguments（动作/文件路径记录）与取样后的工具结果；超长 head 头尾双保留。
 */
public final class SummaryCompactor {

    private static final String SYSTEM = SummaryPrompts.SYSTEM;
    private static final dev.harnessj.log.Log log = dev.harnessj.log.Logs.get("dev.harnessj.compaction");

    /**
     * 压缩双轨之二：机械 Prune（免费而常态，正交于摘要）。循环退出后异步调用。
     * [OC compaction.ts:241-287]：倒序、跳过最近 skipTurns 个 user turn、保护最近 protectTokens、候选 >20k 才动手、只打标记。
     * 候选含 Completed 输出与 Failed 错误输出（错误堆栈同样是上下文增长大户）；中断合成回填除外。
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
            if (m.isHumanTurn()) userTurns++;   // 引擎注入（reminder/continue/子任务报告）不算一轮
            if (userTurns <= SKIP_TURNS) continue;
            for (Part p : m.parts()) {
                if (!(p instanceof Part.ToolCallPart tc) || tc.name().equals(ToolNames.READ_SKILL)) continue;
                String out = prunableOutput(tc);
                if (out == null) continue;
                int est = TokenRatioEstimator.tokensOf(out.length(), ratio);
                total += est;
                cand.add(new Object[]{m, tc, est});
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
            long now = System.currentTimeMillis();
            Part.ToolState marked;
            if (tc.state() instanceof Part.ToolState.Completed c) {
                marked = new Part.ToolState.Completed(c.completedAt(), now, c.output());
            } else {
                Part.ToolState.Failed f = (Part.ToolState.Failed) tc.state();
                marked = new Part.ToolState.Failed(f.at(), f.error(), f.interrupted(), now);
            }
            store.updateToolState(sessionId, m.id(), tc.callId(), marked);
            pruned++;
        }
        log.session(sessionId).info("prune 打标 prunedOutputs={} candTokens={} protectTokens={} ratio={}",
                pruned, total, PROTECT_TOKENS, ratio);
        return pruned;
    }

    /** prune 候选输出：未剪枝的 Completed.output 或 Failed.error（中断合成回填除外）；否则 null。 */
    private static String prunableOutput(Part.ToolCallPart tc) {
        if (tc.state() instanceof Part.ToolState.Completed c && c.compactedAt() == null) return c.output();
        if (tc.state() instanceof Part.ToolState.Failed f && f.compactedAt() == null && !f.interrupted()) return f.error();
        return null;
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

    /** 超长截断：头尾双保留（首部 Goal/Constraints 与尾部近况都是锚点），中段打省略标记。 */
    private static String clipHeadTail(StringBuilder sb, int max) {
        int len = sb.length();
        if (len <= max) return sb.toString();
        int headLen = max / 2;
        return sb.substring(0, headLen) + SummaryPrompts.OMITTED_MIDDLE_MARK + sb.substring(len - (max - headLen));
    }

    /** 工具输出/参数送摘要的取样上限（字符）。 */
    private static String sample(String s) {
        if (s == null) return "";
        return s.substring(0, Math.min(ContextDefaults.DEF_SUMMARY_TOOL_SAMPLE_CHARS, s.length()));
    }

        /**
         * 切点边界对齐：tailStart 必须是某轮 user 消息的起点（非 observation），否则回退到最近的安全起点，
         * 把整段 assistant.tool_call + 其 observation 一并划入尾部，避免拆对。0 与 size 原样返回。
         */
        static int alignBoundary(List<Message> all, int idx) {
            int i = Math.max(0, Math.min(idx, all.size()));
            while (i > 0 && i < all.size()) {
                Message m = all.get(i);
                if (m.isHumanTurn()) return i;   // 切点必须落在真人轮起点，引擎注入不是合法切点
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
         * 计算尾部保护区起点下标（tail 区间 = [返回值, size)，head = [0, 返回值)）。
         *
         * <p><b>默认以「轮」为粒度</b>：返回值落在某个 user 轮起点，天然不拆 tool_call↔observation 对。
         * 保护区大小 = {@code max(tokenBudget, min(lastNturns, ceiling))}：
         * <ul>
         *   <li>tokenBudget：从最后一轮起向前整轮累加、最多不超预算（保底 1 轮）。</li>
         *   <li>lastNturns：最近 N 轮的起点，作为 floor 兜底，≥1 即消灭「单条巨型消息→尾部清零」。</li>
         *   <li>ceiling：floor 撑出的保护区若超 ceiling，按整轮向前回缩，防「N 个巨型 turn」把保护撑爆。</li>
         * </ul>
         *
         * <p><b>「最后一个真人轮自身就超 ceiling」时改走 {@link #shrinkTail}（消息粒度）</b>：
         * 工具密集会话（一次提问跑上百步）里整轮可能有十几万 token，而 ceiling 只有几万字。
         * 此时下方两条路径都会退化成 {@code lastTurn} —— byTurns 的回缩条件
         * {@code byTurns < lastTurn} 恒假，<b>ceiling 形同不存在</b>（纯函数实测：保护区 = ceiling 的
         * 6~8 倍）→ head 只剩一条 system → 压缩对投影零收益 → 溢出判定输入不变 → 预检每轮恒触线
         * → 自挤死循环（即"到 0.6 水位线卡住、必须点暂停才能继续"的直接成因）。
         *
         * <p><b>无真人轮的形状（子智能体会话）同样走 {@link #shrinkTail}</b>：旧实现直接
         * {@code alignBoundary(n)} 返回 size → {@code tailStartId=null} → 投影 tail 全空，实测压完只剩
         * 3 条 57 字（占 usable 的 0.01%，即用户看到的"压缩后上下文掉到约 1%"）。现按预算在尾部切出
         * 若干 step；仅当预算容得下整段（微型历史，本就触不了线）时才退回原语义返回 n。
         * ratio 为无余量 chars→tokens 密度。
         */
        static int resolveTailStart(List<Message> all, double ratio, int tokenBudget, int ceiling, int protectLastTurns) {
            int n = all.size();
            if (n == 0) return 0;
            List<Integer> starts = turnStarts(all);            // 升序：每轮（user 非 observation）起点
            // 无真人轮（子智能体形状）：旧实现直接 alignBoundary(n) → 返回 size → tailStartId=null →
            // 投影 tail 全空，实测压完只剩 3 条 57 字（占 usable 0.01%，即"压缩后掉到约 1%"）。
            // 改走消息粒度 shrinkTail 按预算切出 tail（切点天然落在 assistant.tool_call，不拆对）。
            // 但小历史（budget 容得下全部 → cut=0）时仍返回 n 维持原语义：这类历史本就触不了线，
            // 且返回 n 让 无user轮全入head 用例（2 条微型历史）保持稳定，不引入"head 空=零收益"。
            if (starts.isEmpty()) {
                int cut = shrinkTail(all, ratio, tokenBudget, n);
                return cut <= 0 ? n : cut;
            }
            int last = starts.size() - 1;
            int lastTurn = starts.get(last);
            // 单轮即超 ceiling（工具密集会话：一次提问跑上百步）时，下方 byBudget/byTurns 两条
            // 路径都会退化成 lastTurn —— while 的 `byTurns < lastTurn` 恒假，ceiling 形同不存在，
            // 纯函数实测保护区达 ceiling 的 6~8 倍 → 压缩对投影零收益 → 溢出判定输入不变 →
            // 预检每轮恒触线 → 自挤死循环（即"到 0.6 水位线卡住"的直接成因）。
            // 故此处必须允许在轮内按 token 预算继续回缩。
            if (regionTokens(all, ratio, lastTurn, n) > ceiling) {
                return shrinkTail(all, ratio, tokenBudget, n);
            }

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
         * 消息粒度的尾部回缩：从 {@code n} 往前整条累加，触及 {@code tokenBudget} 即停，
         * 再把切点对齐到 observation <b>之前</b>（切点若落在 observation 上就左移，
         * 使其与配对的 assistant.tool_call 同侧），避免把 tool_call↔observation 拆到 head/tail 两侧。
         *
         * <p>与 {@link #alignBoundary}（只认 {@code isHumanTurn}）不同，本方法<b>不要求</b>切点是真人轮
         * 起点 —— 它恰恰在"轮粒度不可用"的两种形状里被调用：①最后一个真人轮自己就超 ceiling
         * （轮起点正是保护区过大的元凶，按轮切等于没切）；②整段没有真人轮（子智能体会话，
         * 根本没有轮起点可对齐）。
         *
         * <p><b>左移的落点一定是非 observation</b>（{@code cut==0} 或该条不是 observation），故切点
         * 左侧不会留下"无主 tool result"：observation 必定与其 assistant.tool_call 同侧（都在 tail）。
         * 有真人轮时左移天然停在 {@code lastTurn + 1}（轮起点是 isHumanTurn、其上那条 assistant 也非
         * observation，都会先终止循环），故无需额外下界参数（实测见 {@code 并行工具批次整批进tail
         * 但不越轮起点} 用例）。
         *
         * <p><b>保护区的实际下界是「一个完整 step」而非 tokenBudget</b>：一条 assistant 带 N 个
         * tool_call 会产生 N 条连续 observation（并行只读批次），拆对是不允许的，所以这批
         * {@code assistant + N×observation} 必须整块留在 tail。极端下单块就能超 ceiling
         * （实测 3 条 100k 字符的并行结果 = budget 的 37 倍），此时保护区由该块决定 ——
         * 但块<b>之前</b>的历史仍被正常裁进 head，压缩依然有收益；真正兜不住的是 provider 413，
         * 由 {@code DEF_COMPACTION_STALL_LIMIT} 那条止损闸接手，不再空转。
         *
         * <p>返回 {@code 0} 表示"整段都装得进预算"（微型历史），由调用方决定退回哪种语义；
         * 非 0 时保证 tail 至少 1 条（末尾 {@code min(cut, n-1)}）——另一头失效是"tail 清零 →
         * 投影只剩 [marker,summary]"（实测子智能体形状压完只剩 3 条 57 字，占 usable 的 0.01%，
         * 即用户看到的"压缩后上下文掉到约 1%"）。
         */
        static int shrinkTail(List<Message> all, double ratio, int tokenBudget, int n) {
            if (n <= 0) return 0;
            int acc = 0;
            int cut = n;
            // 从尾部往前累加，遇到第一条会撑爆预算的即停（cut 指向该条之后）。
            // cut<n 的短路保证「最后一条无论如何都进 tail」——否则单条即超预算时 tail 会被清零。
            for (int i = n - 1; i >= 0; i--) {
                int tok = TokenRatioEstimator.tokensOf(PromptSizer.messageChars(all.get(i)), ratio);
                if (acc + tok > tokenBudget && cut < n) break;
                acc += tok;
                cut = i;
            }
            // 切点不得落在 observation 上：左移到其 tool_call 之前（整块进 tail）。
            while (cut > 0 && cut < n && all.get(cut).isObservation()) cut--;
            return Math.max(Math.min(cut, n - 1), 0);
        }

        /**
         * 升序收集每轮起点：真人 user 轮（非 observation、非引擎注入）的消息下标。
         *
         * <p>用 {@link Message#isHumanTurn()} 而非 {@code role==USER && !isObservation()}：
         * 后者会把 doom-loop 提醒、压缩续跑提示、子任务报告都算成一轮，实测尾部注入 2 条
         * 就把最近一轮真人提问从保护区挤进 head。
         */
        private static List<Integer> turnStarts(List<Message> all) {
            List<Integer> out = new java.util.ArrayList<>();
            for (int i = 0; i < all.size(); i++) {
                if (all.get(i).isHumanTurn()) out.add(i);
            }
            return out;
        }

        private static int regionTokens(List<Message> all, double ratio, int from, int to) {
            int acc = 0;
            for (int i = from; i < to; i++)
                // body 同源计量：assistant 计 Text+toolName+arguments（text() 不含 arguments 会低估），
                // observation 计其文本（规范化视图里已 prune 的是占位符）。
                acc += TokenRatioEstimator.tokensOf(PromptSizer.messageChars(all.get(i)), ratio);
            return acc;
        }

        @Override
        public void compact(Ctx ctx, String sessionId, Task.Compaction task) throws Exception {
            List<Message> all = store.messages(sessionId);
            int reserved = ContextBudget.reserved(reservedTokens, limit.maxOutputTokens());
            long rawBase = ContextBudget.usableBase(limit, reserved);
            int usable = (int) Math.max(ContextDefaults.DEF_SUMMARY_USABLE_MIN_TOKENS,
                    rawBase > 0 ? rawBase : EngineDefaults.DEF_FALLBACK_CONTEXT_WINDOW - reserved);
            // tail 预算（软目标）与 ceiling（上限）：默认按 usable 比例自适应，绝对值(&gt;0)覆盖，并守住
            // 不变式 tailBudget ≤ ceiling ≤ usable。
            int[] tailPair = resolveTailBudgets(usable, tailBudgetRatio, tailCeilingRatio, tailBudgetTokens, tailCeilingTokens);
            int tailBudget = tailPair[0], tailCeiling = tailPair[1];

            // 1) 切 tail：保护区 = max(token预算, min(最近N轮, ceiling))，整轮对齐，绝不拆 tool↔observation 对。
            // 计量与 head 一律作用于规范化视图（与真实 body 同源）：已 prune 的 observation 按占位符计，
            // 否则尾部 token 被系统性高估 → 保护区被无谓压缩、摘要被迫分析模型看不到的全文。
            double ratio = currentRatio(store, sessionId);
            List<Message> view = HistoryFlattener.normalize(all);
            int tailStart = resolveTailStart(view, ratio, tailBudget, tailCeiling, protectLastTurns);
            StringBuilder head = new StringBuilder();
            String previousSummary = null;
            for (int i = 0; i < tailStart; i++) {
                Message m = view.get(i);
                if (m.summary()) {
                    previousSummary = m.text();   // 单独走增量合并通道，不再重复塞进 head
                    continue;
                }
                if (m.isObservation()) {
                    head.append("[tool result] ").append(sample(m.text())).append('\n');
                    continue;
                }
                for (Part p : m.parts()) {
                    if (p instanceof Part.Text t && !t.synthetic())
                        head.append("[").append(m.role()).append("] ").append(t.text()).append('\n');
                    else if (p instanceof Part.ToolCallPart tc)
                        // arguments 是动作记录（改了哪个文件/跑了什么命令），摘要的 Relevant Files/Progress 依赖它
                        head.append("[tool ").append(tc.name()).append("] ").append(sample(tc.arguments())).append('\n');
                }
            }

            // 2) 生成摘要（tools=null 的小黑屋；媒体/超长已在渲染里截断）。
            int headMax = ContextDefaults.DEF_SUMMARY_HEAD_MAX_CHARS;
            String userPrompt = previousSummary != null
                    ? SummaryPrompts.PREV_SUMMARY_OPEN + previousSummary + SummaryPrompts.PREV_SUMMARY_CLOSE_AND_instr + clipHeadTail(head, headMax)
                    : SummaryPrompts.FIRST_SUMMARY_INSTRUCTION + clipHeadTail(head, headMax);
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
                    tailStart, view.size(), tailBudget, tailCeiling, protectLastTurns, head.length(),
                    previousSummary != null, ratio, usable);

            // 3) 落 [marker, summary]，把 marker 置 completed 并记 tailStartId。
            // tailStartId 取规范化视图切点消息 id（user 轮起点在 raw store 中同 id 存在，投影据此回查）。
            String tailStartId = tailStart < view.size() ? view.get(tailStart).id() : null;
            // marker 是引擎写的（role=USER、无 toolCallId）：不打 ENGINE 就会被"真人轮"判据算成一个轮次，
            // 与 reminder/continue 同罪 —— 压缩恰恰是它出现最多的时机。
            Message marker = new Message(Ids.next(), Message.Role.USER, null,
                    List.of(new Part.Text(SummaryPrompts.COMPACTION_MARKER, true, Part.Origin.ENGINE),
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
                // 续跑提示是引擎写的：不打 ENGINE 就会被"真人轮"判据算成一轮，
                // 而压缩恰恰是它出现最多的时机（注入密集 → 把真人提问挤进 head）。
                String contId = Ids.next();
                store.appendMessage(sessionId, Message.engineUser(contId, SummaryPrompts.COMPACT_CONTINUE));
                // 与 AgentEngine 同格式记账（真实压缩走这里，不是引擎的降级路径；漏记即对账缺一类）
                store.appendEvent(sessionId, InjectionEvent.TYPE, InjectionEvent.payload(
                        "compaction:continue", InjectionEvent.TURN_UNKNOWN, null, contId,
                        SummaryPrompts.COMPACT_CONTINUE));
            }
        }
    }
}
