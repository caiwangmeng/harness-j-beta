package dev.harnessj.engine;

import dev.harnessj.common.EngineDefaults;
import dev.harnessj.schema.Message;

/**
 * 循环顶的<b>纯判定</b>（2026-12-22 拆分第五步）：给定这一轮的事实，决定"退出 / 回循环顶 /
 * 照常发请求"。不取数、不产生副作用。
 *
 * <h3>为什么判定与取数必须分开</h3>
 * 三重退出条件（[OC prompt.ts:1111-1130]）、截断有界补发（SE-1）、溢出预检触线这三段判定，
 * 是主循环里<b>最需要单测</b>、也<b>最难单测</b>的部分 —— 它们原先缠在 {@code loop} 的 190 行里，
 * 想验证"截断补发到第 N 次该终止"就得造一个完整引擎 + store + LLM 脚本。
 * 把判定摘成纯函数后，这些边界可以用几个值直接构造。
 * 取数（buildHistory / peekTasks / 预检快照）一律留在 {@code AgentEngine}：
 * 一旦 Decider 被允许自己去 store 取数，"纯函数"就是假象，单测也起不来（拆分评估 §D3）。
 *
 * <h3>{@link RoundFacts} 的硬约束（§D3，防上帝 DTO）</h3>
 * 只放判定所需的<b>最小事实</b>：8 个分量封顶，类型只能是 record/基本类型/String，
 * <b>禁止</b>出现 {@code SessionStore}/{@code EventBus}/{@code EngineConfig}/任何协作者，
 * 也禁止放"能顺手算点别的"的方法。想加第 9 个分量之前，先确认它不是"把取数塞进判定"。
 *
 * <h3>分支优先级即语义，勿调换</h3>
 * {@link #decide} 的判定顺序与 {@code loop} 里的内联链<b>逐条对应</b>：
 * safety cap → 任务队列 → 三重退出 → 截断（先判封顶再判补发）→ 溢出预检 → 正常轮次。
 * 顺序变了行为就变（例如把"任务队列"让位给"三重退出"，崩溃恢复遗留的压缩任务就永远轮不到执行）。
 */
final class TurnDecider {

    private TurnDecider() {
    }

    /**
     * 一轮循环开始前的全部判定事实。
     *
     * @param turn             已完成的真实轮次数（safety cap 判据）
     * @param hasTasks         持久化任务队列非空（compaction/subtask）
     * @param lastAssistant    视图里最新的 assistant 回合（可为 null）
     * @param lastUser         视图里最新的<b>非 observation</b> user 回合（可为 null）
     * @param effFinish        权威收口值：{@code rs.lastFinish} 优先，缺失才回落 lastAssistant
     * @param truncationResumes 本 run 已补发次数
     * @param overWatermark    溢出预检是否触线（引擎侧用与发送同源的快照算好传入）
     * @param compactionAuto   生效的 {@code compaction.auto}（引擎侧从 config 取好传入）
     */
    record RoundFacts(int turn, boolean hasTasks, Message lastAssistant, Message lastUser,
                      String effFinish, int truncationResumes, boolean overWatermark, boolean compactionAuto) {
    }

    /**
     * 循环顶的下一步。<b>sealed</b>：新增分支必须在这里显式加一类，
     * 引擎侧的 switch 就会编译失败并强制处理，不会出现"悄悄漏一种"。
     */
    sealed interface Verdict {
        /** 结束本轮 run。 */
        record Break(String stopReason) implements Verdict {
        }

        /** 先处理持久化任务队列，然后回循环顶重判（不发请求、不计轮次）。 */
        record DrainTasks() implements Verdict {
        }

        /**
         * 截断已到补发上限 → 按截断终止。
         * <p>与 {@link Break} 分开是有意的：终止原因不同（一个"讲完了"，一个"截断且补不动了"），
         * 混成一个就把"外力截断"和"自然收口"记成同一件事，事后排障指错方向。
         */
        record TruncationGaveUp(String finish) implements Verdict {
        }

        /**
         * 检测到截断且还有补发预算 → 计数自增后<b>照常发请求</b>（不是 continue 回顶）。
         * 语义细节：{@code loop} 里这条分支刻意不 break、落到下面的真实轮次，让模型接着写。
         */
        record ResumeTruncated() implements Verdict {
        }

        /** 预检触线且允许自动压缩 → 入队压缩任务后回循环顶（本轮不发请求）。 */
        record CompactFirst() implements Verdict {
        }

        /**
         * 预检触线但 {@code auto=false} → 照常发请求，由 provider 以 ContextOverflow 明示。
         * 与 {@link RunTurn} 分开是为了留得住"我们其实知道会溢出"这条信息（一次性 WARN + 事件）。
         */
        record RunTurnAnyway() implements Verdict {
        }

        /** 正常一次真实 LLM 轮次。 */
        record RunTurn() implements Verdict {
        }
    }

    /**
     * 循环顶判定。见类注释的分支优先级说明。
     *
     * <p>{@link Verdict#ResumeTruncated} 与 {@link Verdict#RunTurn} 都会走真实轮次，区别只在
     * "要不要先把补发计数 +1 并留痕"；两者刻意不合并成一个 verdict，否则调用方无法区分。
     */
    static Verdict decide(RoundFacts f) {
        if (f.turn() >= EngineDefaults.DEF_SAFETY_TURN_CAP) {
            return new Verdict.Break(EngineDefaults.DEF_STOP_SAFETY_CAP);
        }
        if (f.hasTasks()) {
            return new Verdict.DrainTasks();
        }
        if (naturalFinish(f.lastAssistant(), f.lastUser())) {
            return new Verdict.Break(EngineDefaults.DEF_STOP_NATURAL);
        }
        if (isTruncatedFinish(f.effFinish())) {
            return f.truncationResumes() >= EngineDefaults.DEF_TRUNCATION_RESUME_LIMIT
                    ? new Verdict.TruncationGaveUp(f.effFinish())
                    : new Verdict.ResumeTruncated();
        }
        if (f.overWatermark()) {
            return f.compactionAuto() ? new Verdict.CompactFirst() : new Verdict.RunTurnAnyway();
        }
        return new Verdict.RunTurn();
        // 注意：safety-cap 分支在 loop 里其实早于 buildHistory 执行（buildHistory 会 publish
        // ViewShaped，属可观测副作用，影子期绝不能挪动它的位置）。这里保留该分支是为了
        // 第 5b 步正式切换时判定完整；影子期这一支永远不会被比较到。
    }

    /**
     * 真实轮次跑完后的收尾判定（三个入参都是引擎已经拿到的值，故不需要 DTO）。
     *
     * <p>{@code hadCalls==false} <b>不立即 break</b> 是刻意的：回到循环顶重判，
     * 若用户在运行期间注入了新消息（lastUser 新于 lastAssistant），三重退出不满足就自然进入下一轮
     * —— 这就是运行中转向（steering）的实现（[OC prompt.ts 每轮重载的红利]）。
     */
    static AfterRound afterRound(boolean blocked, boolean hadCalls, boolean lastStep) {
        if (blocked) return AfterRound.BLOCKED;
        if (!hadCalls) return lastStep ? AfterRound.MAX_TURNS : AfterRound.CONTINUE_TOP;
        return AfterRound.NEXT_TURN;
    }

    /** 轮次收尾的三态。 */
    enum AfterRound {
        /** 人工拒绝/权限拒绝导致本轮作废。 */
        BLOCKED,
        /** 没出工具且是最后一步 → 按 max_turns 收口。 */
        MAX_TURNS,
        /** 没出工具但非最后一步 → 回循环顶重判（steering 靠这条）。 */
        CONTINUE_TOP,
        /** 出了工具 → 继续下一轮。 */
        NEXT_TURN
    }

    /**
     * 该 assistant 回合是否算「模型自己把话讲完了」（终态）。
     *
     * <p>旧判据是 {@code FINISH_STOP.equals(finishReason)}，而 FINISH_STOP 本身由
     * 「本步有没有出工具」推导 —— 判据自证，只要模型把动作写进叙述而没发出 tool_use，
     * run 就就地静默终止（实测 7 次，全部表现为「冒号收尾 + 用户手动发继续」）。
     *
     * <p>现在按收口来源分档，且<b>必须用白名单</b>：{@code tool-calls} 属于"还要继续"而非终态
     * —— 它的 observation 写库后 {@code hasUnresolvedTools()} 即为 false，若误判成终态，
     * 三重退出条件就会在第一步执行完工具时 break，工具结果永远喂不回模型（整个循环报废）。
     * <ul>
     *   <li>终态可退出：{@code stop}（end_turn/网关方言）、{@code refusal}（安全拒绝——
     *       重试还是拒绝，纯烧钱，故算终态）。</li>
     *   <li>非终态：{@code tool-calls}、{@code length}（max_tokens 触顶）、
     *       {@code stream-truncated}（SSE 掐流）、{@code null}（空壳/崩溃残留）。</li>
     *   <li>未知取值（如 mock 自定义串）非终态，与旧判据 {@code equals(FINISH_STOP)} 行为一致。</li>
     * </ul>
     */
    static boolean isFinishedText(Message m) {
        String f = m.finishReason();
        return Message.FINISH_STOP.equals(f) || Message.FINISH_REFUSAL.equals(f);
    }

    /** 该收口是否「外力截断」——需要补发而非收工的那一类。 */
    static boolean isTruncatedFinish(String f) {
        return Message.FINISH_LENGTH.equals(f) || Message.FINISH_STREAM_TRUNCATED.equals(f);
    }

    /**
     * 三重退出条件（[OC prompt.ts:1111-1130]）：最新 assistant 已收口、没有未配对的工具调用、
     * 且<b>不早于</b>最新一条真人 user 消息。
     *
     * <p>三条各挡一种误停：①收口非终态 → 模型还在动作链中间；②有未解析 tool_use → 结果还没喂回；
     * ③lastUser 更新 → 用户在本轮期间追加了指令（转向），必须再答一次。
     * 第③条用 id 字典序比较（id 单调增，与 {@code HistoryView.last} 同一真相）。
     */
    static boolean naturalFinish(Message lastAssistant, Message lastUser) {
        return lastAssistant != null && !lastAssistant.hasUnresolvedTools()
                && (lastUser == null || lastAssistant.id().compareTo(lastUser.id()) > 0)
                && isFinishedText(lastAssistant);
    }
}
