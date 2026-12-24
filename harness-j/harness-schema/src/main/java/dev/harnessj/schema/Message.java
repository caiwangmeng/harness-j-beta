package dev.harnessj.schema;

import java.util.List;

/**
 * 统一消息模型 —— 全系统唯一"通用语言"，Provider/Tools/Engine/Store 只依赖它。[JC §1][OC schema/src/v1/session.ts]
 *
 * <p>关键约束：
 * <ul>
 *   <li>工具结果没有独立角色：包装为 {@code Role=USER + toolCallId}，兼容各模型 API。[JC]</li>
 *   <li>id 单调递增（{@link Ids}），压缩重排后仍可按 id 取 latest，而非数组位置。[OC prompt.ts:1096]</li>
 *   <li>summary=true 标记"压缩摘要消息"；{@code synthetic=true} 的 Part 落库但渲染请求时剔除。[OC]</li>
 *   <li>{@code Part.Text.origin} 标记"这段是谁写的"（HUMAN/TOOL/ENGINE/SUBAGENT）。
 *       它与 synthetic 是<b>两个正交维度</b>：引擎注入必须发给模型（synthetic=false）但仍需可判别，
 *       所以靠 origin 而非 synthetic 表达来源。{@link #isHumanTurn()} 即据此把引擎注入从"真人轮"里剔除。</li>
 * </ul>
 */
public record Message(String id, Role role, String toolCallId, List<Part> parts,
                      Usage usage, String finishReason, boolean summary, long createdAt) {

    /**
     * 退出原因常量：与 OpenAI 兼容语义对齐。[JC §2.3]
     *
     * <p><b>终态性分两类</b>（P0-1B 的判据基础）：{@link #FINISH_STOP}/{@link #FINISH_REFUSAL}
     * 是"模型自己说完了"——可作为退出闸口的终态；{@link #FINISH_LENGTH}/
     * {@link #FINISH_STREAM_TRUNCATED} 是"外力打断"——内容不完整，不能当自然结束，
     * 否则就把截断读成收工（实测：飞书会话 7 次半句收口即此类，见
     * 历史迭代/20261220_飞书会话反复中断-半句收口根因.md）。
     *
     * <p>新增值的兼容约束：{@code finishReason} 以字符串落库（{@code MessageJson}），
     * 旧数据只有 stop/tool-calls，反序列化按原样取回，不需要迁移。
     */
    public static final String FINISH_STOP = "stop";
    public static final String FINISH_TOOL_CALLS = "tool-calls";
    /** 被 max_tokens 触顶切断：输出不完整，<b>非终态</b>（provider: {@code max_tokens}/{@code length}）。 */
    public static final String FINISH_LENGTH = "length";
    /** 安全策略拒绝：内容不会续写，<b>终态</b>（provider: {@code refusal}/{@code content_filter}）。 */
    public static final String FINISH_REFUSAL = "refusal";
    /**
     * SSE 流没收到收口事件就结束（掐流/半开连接）：内容不完整，<b>非终态</b>。
     * 与 {@link #FINISH_LENGTH} 分开是因为处置不同——截断可重试，触顶重试也是白烧钱。
     */
    public static final String FINISH_STREAM_TRUNCATED = "stream-truncated";

    public static Message system(String id, String text) {
        return new Message(id, Role.SYSTEM, null, List.of(new Part.Text(text, false)), null, null, false, now());
    }

    public static Message user(String id, String text) {
        return new Message(id, Role.USER, null, List.of(new Part.Text(text, false, Part.Origin.HUMAN)), null, null, false, now());
    }

    /**
     * 引擎注入的祈使句（doom-loop 提醒 / 压缩续跑提示）。{@code synthetic=false}：必须继续发给模型，
     * 否则防呆提醒静默失效；靠 {@code origin=ENGINE} 表达来源，使轮次判据与审计能识别它。
     */
    public static Message engineUser(String id, String text) {
        return engineUser(id, text, Part.Origin.ENGINE);
    }

    /** 同上，可指定来源（子智能体报告用 {@link Part.Origin#SUBAGENT}）。 */
    public static Message engineUser(String id, String text, Part.Origin origin) {
        return new Message(id, Role.USER, null, List.of(new Part.Text(text, false, origin)), null, null, false, now());
    }

    /**
     * 工具观察结果：USER 角色 + toolCallId 回填，维系推理链。[JC §1]
     */
    public static Message observation(String id, String toolCallId, String output) {
        return new Message(id, Role.USER, toolCallId,
                List.of(new Part.Text(output, false, Part.Origin.TOOL)), null, null, false, now());
    }

    /**
     * 正文<b>整段</b>由引擎书写、但必须走工具结果通道的 observation
     * （doom-loop 拦停 / 权限拒绝 / 人工拒绝 —— 工具其实没执行）。
     *
     * <p>与 {@link #observation(String, String, String)} 的唯一区别是 {@code origin=ENGINE}：
     * 保持 {@code toolCallId} 以维系 tool_use↔tool_result 配对硬约束，但不再谎报"这是工具输出"。
     */
    public static Message engineObservation(String id, String toolCallId, String text) {
        return new Message(id, Role.USER, toolCallId, List.of(Part.Text.engine(text)), null, null, false, now());
    }

    /**
     * 工具观察结果 + 引擎尾注<b>分列</b>：工具原文一个 part（{@code TOOL}），引擎文案一个 part（{@code ENGINE}）。
     *
     * <p>这是"不可信数据"与"可信指令"的结构隔离点——旧实现把引擎祈使句字符串拼进工具输出尾巴，
     * 于是外部内容只要出现同名前缀就能冒充引擎，而模型也分不清哪句是谁写的。
     * hint 为 null 时退化成单 part（与历史行为完全一致）。
     */
    public static Message observation(String id, String toolCallId, String output, String engineHint) {
        if (engineHint == null || engineHint.isEmpty()) return observation(id, toolCallId, output);
        return new Message(id, Role.USER, toolCallId,
                List.of(new Part.Text(output, false, Part.Origin.TOOL), Part.Text.engine(engineHint)),
                null, null, false, now());
    }

    // ---------- 工厂 ----------

    /**
     * 空的 assistant 消息行——先落库、part 增量补充（持久化优先）。[OC prompt.ts:1186]
     */
    public static Message assistant(String id) {
        return new Message(id, Role.ASSISTANT, null, List.of(), null, null, false, now());
    }

    private static long now() {
        return System.currentTimeMillis();
    }

    public boolean isObservation() {
        return role == Role.USER && toolCallId != null;
    }

    /**
     * 本条消息的文本是否<b>整段</b>由引擎（或子智能体）代笔——即没有任何真人/工具/未标注文本。
     *
     * <p>刻意用"全部"而非"包含"：observation 拆成 [TOOL 原文, ENGINE 尾注] 后若按"包含"判，
     * 一条工具结果会被整体误判成引擎消息（身份颠倒）。反向地，子智能体报告虽非 ENGINE
     * 但也绝非真人说的话，故与 ENGINE 同等对待。
     *
     * <p>三点刻意的选择：
     * <ul>
     *   <li><b>不看 synthetic</b>：压缩 marker 的文本 part 是 {@code synthetic=true} 且由引擎写，
     *       跳过 synthetic 会让 marker 漏判成"真人轮"——而它恰只在压缩时出现；</li>
     *   <li><b>未标注（{@code origin==null}）算作非代笔</b>：旧库行与既有构造点行为逐字节不变；</li>
     *   <li>掺有任何其它来源即判 false（保守，等价于修复前的旧行为）。</li>
     * </ul>
     */
    public boolean isEngineAuthored() {
        boolean proxy = false, other = false;
        for (Part p : parts) {
            if (!(p instanceof Part.Text t)) continue;
            if (t.origin() == Part.Origin.ENGINE || t.origin() == Part.Origin.SUBAGENT) proxy = true;
            else other = true;
        }
        return proxy && !other;
    }

    /**
     * 是否算作"真人轮"—— <b>压缩/视图/投影的唯一轮次判据</b>。
     *
     * <p>旧判据是 {@code role==USER && !isObservation()}，而引擎注入（doom-loop 提醒、压缩续跑提示、
     * 子任务报告、压缩 marker）走的正是 {@code role=USER + toolCallId=null}，于是每条注入都白占一个
     * user-turn 名额：实测尾部注入 2 条即让 {@code protectLastTurns=2} 的保护区窗口只剩注入本身，
     * 最近一轮真人提问反被划入 head 送去摘要。用本方法即可把这些伪轮剔除。
     */
    public boolean isHumanTurn() {
        return role == Role.USER && !isObservation() && !isEngineAuthored();
    }

    /**
     * 是否算「渲染轨的一轮起点」—— <b>页面/回放唯一轮次判据</b>，也是 {@code turnCount} 的口径。
     *
     * <p>比 {@link #isHumanTurn()} 再严一档：整段文本都是 {@code synthetic} 的行同样不算轮。
     * 因为 {@code isEngineAuthored()} 刻意<b>不看 synthetic</b>（它服务压缩轨，判"该不该保护真人
     * 提问"，看 synthetic 会把压缩摘要误判成注入），而<b>老库的压缩 marker</b> 正是
     * {@code Part.Text(text, synthetic=true)} 且 <b>origin 缺省</b>——{@code origin} 是后加的分量
     * （见 {@link Part.Text} 注释）。这类行 {@code isHumanTurn()} 判 true，
     * 前端 {@code js/history.js#isEngineInject} 却按注入处理、绝不为它开 {@code .wrap.turn}。
     *
     * <p>为什么必须存在"渲染轨"这个独立口径：速览条目（{@code /api/rail}）与总数（{@code turnCount}）
     * 都得等于"前端实际画出来的 .wrap.turn 数"。任一处用了更宽的 {@code Seq.turnStart()}，
     * 就会造出索引里有行、DOM 里无宿主的<b>点不到的死条目</b>，或者"共 17 轮 / 18 轮"两个总数打架
     * （实测 web-1797933187331，见 历史迭代/20261223_速览引擎注入伪轮-实施记录.md）。
     *
     * <p>判据与前端 {@code isEngineInject} 逐字同构（前端是 {@code tp.every(注入)}，这里是它的对偶
     * {@code !tp.some(人写)}）：{@code parts} 里只要有<b>任一</b>非 synthetic、非 ENGINE/SUBAGENT
     * 的文本段，就仍是真人轮（掺了真人那句话就不是注入）。没有任何 text part 的行维持旧行为
     * （算轮）——不因数据形状意外吞掉一轮。
     *
     * <p><b>刻意不复用 {@link #isEngineAuthored()}</b>：下面那个循环已经完整覆盖了它在本判据里的
     * 作用（"整段都是 ENGINE/SUBAGENT"⇔"不存在人写/工具写的文本段"），再调一次是双份实现 ——
     * 变异测试实测两处各删其一时行为不变、必须同删才红，正是冗余的信号。
     * 单一判据只写在循环里这一处。
     */
    public boolean isRenderTurn() {
        if (role != Role.USER || isObservation()) return false;
        boolean anyText = false;
        for (Part p : parts) {
            if (!(p instanceof Part.Text t)) continue;
            anyText = true;
            if (!t.synthetic() && t.origin() != Part.Origin.ENGINE && t.origin() != Part.Origin.SUBAGENT) {
                return true;
            }
        }
        return !anyText;
    }

    public String text() {
        StringBuilder sb = new StringBuilder();
        for (Part p : parts) {
            if (p instanceof Part.Text t && !t.synthetic()) {
                if (!sb.isEmpty()) sb.append('\n');
                sb.append(t.text());
            }
        }
        return sb.toString();
    }

    // ---------- 视图辅助 ----------

    public List<Part.ToolCallPart> toolCalls() {
        return parts.stream().filter(p -> p instanceof Part.ToolCallPart).map(Part.ToolCallPart.class::cast).toList();
    }

    /**
     * 是否存在未终结（pending/running）的 tool call —— 退出条件三校验之一。[OC prompt.ts:1111-1130]
     */
    public boolean hasUnresolvedTools() {
        return toolCalls().stream().anyMatch(p -> !p.state().terminal());
    }

    public Message withParts(List<Part> newParts) {
        return new Message(id, role, toolCallId, newParts, usage, finishReason, summary, createdAt);
    }

    public Message withFinish(String reason, Usage u) {
        return new Message(id, role, toolCallId, parts, u == null ? usage : u, reason, summary, createdAt);
    }

    public enum Role {SYSTEM, USER, ASSISTANT}

    public record Usage(int input, int output, int reasoning, int cacheRead, int cacheWrite) {
        public static final Usage ZERO = new Usage(0, 0, 0, 0, 0);

        /**
         * 本次请求完整 prompt 占用 = 未缓存输入 + 缓存读 + 缓存写（不含 output/reasoning）。
         * 与动态 Tokenizer 采样分子同口径，也是溢出判定的正确基线：reasoning 不回放进
         * 后续 body，output 将以"锚点重放"身份计入增量——基线重复含它们即双计。
         */
        public long promptTokens() {
            return (long) input + cacheRead + cacheWrite;
        }

        /**
         * 上下文占用估算总量。[OC overflow.ts:31]
         */
        public int total() {
            return input + output + reasoning + cacheRead + cacheWrite;
        }
    }

    /**
     * ToolCall.arguments 保持原始 JSON 延迟解析，Main Loop 对工具细节完全无知。[JC 约束2]
     */
    public record ToolCallRef(String id, String name, String rawArguments) {
    }
}
