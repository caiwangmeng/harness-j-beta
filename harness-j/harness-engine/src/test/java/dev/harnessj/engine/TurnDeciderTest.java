package dev.harnessj.engine;

import dev.harnessj.common.EngineDefaults;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.Part;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link TurnDecider} 的纯判定单测 —— 这是把判定从 {@code loop} 里摘出来的<b>唯一理由</b>。
 *
 * <p>没这些用例之前，想验证"截断补发到第 N 次该终止"或"tool-calls 绝不能算终态"，
 * 都得造完整引擎 + store + LLM 脚本，且断言只能停在"整个 run 的 stopReason"这一粗粒度上；
 * 现在用几个值直接构造即可。若本文件不存在，S5 就只是把代码搬了个地方，没换来任何东西。
 *
 * <p>覆盖优先给<b>曾出过事故</b>的边界（判据来自 loop 的实测教训注释），而非穷举组合：
 * tool-calls 误判终态 → 循环报废；lastUser 更新不退出 → 转向失效；截断无界补发 → 一路烧到 safety_cap。
 */
class TurnDeciderTest {

    /**
     * 夹具用的 id：{@code Ids.next()} 是"毫秒时间戳-序号"，<b>字典序即时间序</b>，
     * 三重退出条件第③条（assistant 须新于 lastUser）就是靠这个性质比的。
     * 所以下面凡是"讲完了"的场景都得写 U_OLD &lt; A_DONE，反过来就是"用户又追加了话"。
     * （第一版随手写了 "u1"/"a1"，字典序恰好反了 —— 真实 id 永远是 user 在前，故断言必假。）
     */
    private static final String U_OLD = "0000000001000-000001";
    private static final String A_DONE = "0000000002000-000002";
    private static final String U_NEW = "0000000003000-000003";

    private static TurnDecider.RoundFacts facts(int turn, boolean hasTasks, Message lastA, Message lastU,
                                                String effFinish, int resumes) {
        return new TurnDecider.RoundFacts(turn, hasTasks, lastA, lastU, effFinish, resumes, false, true);
    }

    private static Message assistant(String id, String finish) {
        return Message.assistant(id).withFinish(finish, null);
    }

    // ---------------- 三重退出条件 ----------------

    @Test
    void 讲完话且无新输入_才自然退出() {
        var v = TurnDecider.decide(facts(1, false, assistant(A_DONE, Message.FINISH_STOP),
                Message.user(U_OLD, "问"), null, 0));
        assertEquals(TurnDecider.Verdict.Break.class, v.getClass());
        assertEquals(EngineDefaults.DEF_STOP_NATURAL, ((TurnDecider.Verdict.Break) v).stopReason());
    }

    /**
     * tool-calls <b>不是</b>终态。这条错了整个 ReAct 循环报废：observation 写库后
     * hasUnresolvedTools() 即为 false，若把 tool-calls 判成终态，第一步执行完工具就 break，
     * 工具结果永远喂不回模型（原注释标注为实测事故）。
     */
    @Test
    void 出了工具_绝不退出() {
        var v = TurnDecider.decide(facts(1, false, assistant(A_DONE, Message.FINISH_TOOL_CALLS),
                Message.user(U_OLD, "问"), null, 0));
        assertFalse(v instanceof TurnDecider.Verdict.Break, "tool-calls 误判终态会让工具结果永不喂回");
    }

    /** 安全拒绝算终态：重试还是拒绝，纯烧钱。 */
    @Test
    void 安全拒绝_算终态退出() {
        var v = TurnDecider.decide(facts(1, false, assistant("a1", Message.FINISH_REFUSAL), null, null, 0));
        assertEquals(TurnDecider.Verdict.Break.class, v.getClass());
    }

    /**
     * 运行中转向（steering）：模型已收口，但用户在本轮期间又发了话 → <b>不许退出</b>。
     * 这是 !hadCalls 分支"不立即 break、回循环顶重判"能生效的前提。
     */
    @Test
    void 收口后用户追加指令_不退出要再答() {
        var v = TurnDecider.decide(facts(1, false, assistant(A_DONE, Message.FINISH_STOP),
                Message.user(U_NEW, "改成这样"), null, 0));
        assertFalse(v instanceof TurnDecider.Verdict.Break,
                "lastUser(u2) 新于 lastAssistant(a1) 时必须继续，否则用户追加的指令被吞");
    }

    /** 有未配对的工具调用（崩溃残留/半途）→ 不许退出。 */
    @Test
    void 工具未解析_不退出() {
        Message pending = Message.assistant("a1")
                .withParts(List.of(Part.pendingToolCall("c1", "bash")))
                .withFinish(Message.FINISH_STOP, null);
        assertFalse(TurnDecider.naturalFinish(pending, null),
                "hasUnresolvedTools 为真时绝不能算讲完");
    }

    /** 空壳/崩溃残留（finish=null）非终态 —— 与旧判据 equals(FINISH_STOP) 行为一致。 */
    @Test
    void 空壳收口_非终态() {
        assertFalse(TurnDecider.isFinishedText(assistant("a1", null)));
        assertFalse(TurnDecider.isFinishedText(assistant("a1", "mock-unknown")));
        assertTrue(TurnDecider.isFinishedText(assistant("a1", Message.FINISH_STOP)));
    }

    // ---------------- 截断有界补发（SE-1） ----------------

    @Test
    void 截断_未达上限要补发() {
        var v = TurnDecider.decide(facts(1, false, assistant(A_DONE, Message.FINISH_LENGTH),
                Message.user(U_OLD, "写长文"), Message.FINISH_LENGTH, 0));
        assertEquals(TurnDecider.Verdict.ResumeTruncated.class, v.getClass(),
                "截断确实该续（内容没写完），且不 break、落到真实轮次重发");
    }

    /** 封顶必须有：每次补发都是一整个请求（本机 max_tokens 32000），无界即烧钱。 */
    @Test
    void 截断_达上限按截断终止() {
        var v = TurnDecider.decide(facts(1, false, assistant(A_DONE, Message.FINISH_LENGTH),
                Message.user(U_OLD, "写长文"), Message.FINISH_LENGTH, EngineDefaults.DEF_TRUNCATION_RESUME_LIMIT));
        assertTrue(v instanceof TurnDecider.Verdict.TruncationGaveUp,
                "补发到达上限必须终止，否则一路重发到 safety_cap（实测过 5000 次）");
        assertEquals(Message.FINISH_LENGTH, ((TurnDecider.Verdict.TruncationGaveUp) v).finish());
    }

    /** stream-truncated（SSE 掐流）与 length 同档，都属外力截断。 */
    @Test
    void 掐流也算外力截断() {
        assertTrue(TurnDecider.isTruncatedFinish(Message.FINISH_STREAM_TRUNCATED));
        assertFalse(TurnDecider.isTruncatedFinish(Message.FINISH_TOOL_CALLS),
                "出了工具不是截断，不能被误判成需要补发");
    }

    // ---------------- 优先级：任务队列 > 退出 ----------------

    /**
     * 崩溃恢复场景：队列里有遗留压缩任务时，<b>即使</b>历史已"讲完话"也必须先处理任务。
     * 顺序若反，遗留任务永远轮不到执行（Task 的"崩溃后仍会执行"语义落空）。
     */
    @Test
    void 任务队列优先于退出判定() {
        var v = TurnDecider.decide(facts(1, true, assistant(A_DONE, Message.FINISH_STOP),
                Message.user(U_OLD, "问"), null, 0));
        assertEquals(TurnDecider.Verdict.DrainTasks.class, v.getClass());
    }

    // ---------------- 溢出预检 ----------------

    /**
     * 溢出分支必须建立在「还没讲完」之上：真实 loop 里退出判定<b>优先于</b>溢出预检，
     * 历史若已三重退出就压根走不到预检（上一版喂了 FINISH_STOP，故两条都判成 Break）。
     */
    @Test
    void 触线且允许自动压缩_先压再发() {
        var f = new TurnDecider.RoundFacts(1, false, assistant(A_DONE, Message.FINISH_TOOL_CALLS),
                Message.user(U_OLD, "更早"), null, 0, true, true);
        assertEquals(TurnDecider.Verdict.CompactFirst.class, TurnDecider.decide(f).getClass());
    }

    /**
     * 优先级本身：已三重退出 + 触线 → <b>仍应退出</b>，不该被拉去压缩。
     * 顺序若反，一个已答完的会话会因为历史长期偏大而被反复压缩（每回都要人工点继续）。
     */
    @Test
    void 退出判定优先于溢出预检() {
        var f = new TurnDecider.RoundFacts(1, false, assistant(A_DONE, Message.FINISH_STOP),
                Message.user(U_OLD, "更早"), null, 0, true, true);
        assertEquals(TurnDecider.Verdict.Break.class, TurnDecider.decide(f).getClass(),
                "讲完话就该收，触线也不该再触发压缩");
    }

    /** auto=false：不自动压缩，照常发请求由 provider 以 ContextOverflow 明示（一次性 WARN 另行处理）。 */
    @Test
    void 触线但关了自动压缩_照常发() {
        var f = new TurnDecider.RoundFacts(1, false, assistant(A_DONE, Message.FINISH_TOOL_CALLS),
                Message.user(U_OLD, "更早"), null, 0, true, false);
        assertEquals(TurnDecider.Verdict.RunTurnAnyway.class, TurnDecider.decide(f).getClass());
    }

    @Test
    void 轮次触顶_safety_cap() {
        var v = TurnDecider.decide(facts(EngineDefaults.DEF_SAFETY_TURN_CAP, false, null, null, null, 0));
        assertEquals(EngineDefaults.DEF_STOP_SAFETY_CAP, ((TurnDecider.Verdict.Break) v).stopReason());
    }

    // ---------------- 轮次收尾（afterRound） ----------------

    @Test
    void 人工拒绝_本轮作废() {
        assertEquals(TurnDecider.AfterRound.BLOCKED, TurnDecider.afterRound(true, true, false));
    }

    /** 没出工具且非最后一步 → 回循环顶重判（转向靠这条）。 */
    @Test
    void 没出工具_回顶重判而非立即退出() {
        assertEquals(TurnDecider.AfterRound.CONTINUE_TOP, TurnDecider.afterRound(false, false, false));
        assertEquals(TurnDecider.AfterRound.MAX_TURNS, TurnDecider.afterRound(false, false, true));
        assertEquals(TurnDecider.AfterRound.NEXT_TURN, TurnDecider.afterRound(false, true, false));
    }
}
