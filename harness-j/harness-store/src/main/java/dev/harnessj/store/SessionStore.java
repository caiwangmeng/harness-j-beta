package dev.harnessj.store;

import dev.harnessj.schema.Message;
import dev.harnessj.schema.Part;
import dev.harnessj.schema.Seq;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 会话持久化与投影读写接口 —— 持久化优先的地基。[JC F-23][详细设计 §8.1]
 *
 * <p>写路径：业务动作 → 追加事件 → 同事务更新投影。读路径全走投影。
 * 引擎每轮从 {@link #workingMemory} 重载历史，内存不持有真源，故崩溃天然可续跑。
 */
public interface SessionStore {

    Session create(String id, String workDir, String model);

    Optional<Session> session(String id);

    List<Session> listSessions();

    void updateSession(Session session);

    /**
     * 删除会话及其消息/事件/任务/待办（不可撤销）。
     *
     * @return 是否真的删掉了一条会话
     */
    boolean deleteSession(String sessionId);

    /**
     * 追加消息，返回落库后的消息（id 若为空则生成）。
     */
    Message appendMessage(String sessionId, Message msg);

    /**
     * 按 id 整体替换消息（用于 assistant 增量落 part / 写 finish）。
     */
    void replaceMessage(String sessionId, Message msg);

    /**
     * 便捷：向已存在的 assistant 消息尾部追加一个 part。
     */
    void appendPart(String sessionId, String messageId, Part part);

    /**
     * 便捷：替换某消息内指定 callId 的 tool part 状态。
     */
    void updateToolState(String sessionId, String messageId, String callId, Part.ToolState state);

    /**
     * 全量历史（审计/回放用，未压缩视图）。
     *
     * <p>引擎每轮重载历史走这条（配合 {@link #workingMemory}），<b>不要</b>为分页改它——
     * Web 端的分页历史另有 {@link #pageMessages}，两条路径互不影响。
     */
    List<Message> messages(String sessionId);

    /**
     * 分页历史（审计/回放视图，未压缩）。返回 seq 严格小于 {@code beforeSeq} 的最近 {@code limit} 条，
     * 按 seq <b>升序</b>返回，便于调用方直接顺序渲染。[历史分页方案 §3.2]
     *
     * <p>刻意返回 {@link Seq}（游标 + 消息）而不是裸 {@code List<Message>}：seq 不在
     * {@code MessageJson.toJson} 的输出里，前端要靠它做「展开全文」的回源游标与向上翻页的锚点。
     *
     * @param beforeSeq {@code <=0} 表示从最新一条开始往前取
     */
    List<Seq> pageMessages(String sessionId, long beforeSeq, int limit);

    /**
     * 会话内最大 seq（最新游标）；空会话返回 0。
     *
     * <p>与 store 内部的"下一个 seq"不是同一个值：这里返回<b>最后已存在</b>的一个。
     * 拿它当游标传给 {@link #pageMessages} 的 before 会正好跳过最新那条消息（差 1 的坑）。
     */
    long lastSeq(String sessionId);

    /**
     * 会话消息总数（给前端显示"已加载 X / Y"）。负数会话/不存在的会话返回 0。
     */
    int messageCount(String sessionId);

    /**
     * 会话内的「轮数」= <b>渲染轨</b>轮边界条数，口径与 {@code Message#isRenderTurn()} 严格一致
     * （Role=USER、非 observation、且不是引擎注入）。分页响应里的 totalTurns 用它。
     *
     * <p><b>为什么是渲染轨而不是 UI 轨（{@code Seq.turnStart()}）</b>：这个数直接进页面两处
     * "总轮数"（{@code /api/history}、{@code /api/rail} 的 {@code totalTurns}），必须等于前端
     * 实际画出的 {@code .wrap.turn} 数与速览条目数。用更宽的 UI 轨就会出现同一会话并列
     * 「已加载 N / 18 轮」与「共 17 轮」两个总数（实测 web-1797933187331，差的那 1 是
     * doom-loop 防死循环提醒注入）。
     *
     * <p><b>与压缩轨的口径差（仍有意保留）</b>：压缩/视图轨（{@code Compactor.protectStartByTurns}、
     * {@code SummaryCompactor.turnStarts/alignBoundary/prune}）用 {@code Message.isHumanTurn()}，
     * 那里错一轮就会把真人提问挤进摘要区、直接改变模型看到什么，所以它不看 synthetic；
     * 而本方法看（老库压缩 marker 只有 synthetic=true、origin 缺省）。两者只在"整段 synthetic
     * 且 origin 缺省"这种老库形态上相差，见 {@code Message#isRenderTurn()}。
     *
     * <p>切页判据 {@code ServeCommand.cutTurns} <b>仍用 UI 轨</b>（游标推进语义，换判据会改变
     * 每页装多少内容、影响已验收的首屏体积）。渲染轨恒为 UI 轨的子集，故页内计数
     * （{@code countTurns}）与总数同轨后，「已加载」不可能超过「总共」。
     *
     * <p>别拿 {@code Session#turns()} 替代：那是引擎每<b>模型步</b> +1 的累计值（含子智能体回计），
     * 一次用户提问可能烧掉几十步（实测本库某会话 turns=234 而真人轮只有 17）。
     * 页面若把两套"轮"混着显示，就会出现顶栏与分页器互相打脸。
     */
    int turnCount(String sessionId);

    /**
     * 发给模型的投影视图：filterCompacted —— 只取最近一次已完成压缩之后的窗口，
     * 并把顺序重排、剔除孤儿 ToolResult。[OC message-v2.ts:520-576]
     */
    List<Message> workingMemory(String sessionId);

    // ---- 任务队列 ----

    void enqueueTask(String sessionId, Task task);

    List<Task> peekTasks(String sessionId);

    void completeTask(String sessionId, String taskId);

    // ---- 事件日志（append-only，事件溯源真源；重放能力 M7 补齐）----

    void appendEvent(String sessionId, String type, String payloadJson);

    /**
     * 读某类事件的最后一条 payload（append-only 日志上的"当前状态"投影，供 /api/stats 之类只读接口用）。
     * 事件溯源真源仍在 event 表：任何缓存都可从它重建，不额外开列。
     *
     * @return payload JSON；该会话从未发过此类事件返回 null
     */
    String latestEventPayload(String sessionId, String type);

    /**
     * 读某类事件的最近 {@code limit} 条 payload，按写入顺序<b>升序</b>返回（便于直接累加/求最大）。
     *
     * <p>存在的理由：一类"当前状态"用 {@link #latestEventPayload} 就够，但<b>累计与分布</b>
     * （本会话工具总耗时、最慢的那次调用）必须看多条。刻意不做 SQL 聚合下推 —— 计时事件的
     * 单条 payload 只有百来字节，limit 到千位量级时全读比让 store 理解业务字段更划算，
     * 也不给存储层塞进"只服务一个报表"的专用查询。
     *
     * @param limit {@code <=0} 返回空表；实现侧有硬上限，超大值会被收敛（事件表可能几十万行）
     * @return 永不 null；该会话从未发过此类事件返回空表
     */
    List<String> recentEventPayloads(String sessionId, String type, int limit);

    // ---- 扩展 ----

    /**
     * 记账聚合（CostTracker 写入；三层汇总的 session 层）。[OC projector.applyUsage]
     *
     * @param input      未缓存的输入 token
     * @param cacheRead  命中缓存读回的输入 token
     * @param cacheWrite 写入缓存的输入 token
     * @param output     输出（含 reasoning）
     */
    void addUsage(String sessionId, double cost, long input, long cacheRead, long cacheWrite, long output);

    /**
     * 轮次累计（引擎每轮 +1；子智能体回合计 +N）。session 内只增不减，
     * 与 token 同为服务端真源，页面刷新后仍可读。
     */
    void addTurns(String sessionId, long n);

    void setTitle(String sessionId, String title);

    /**
     * 写入用户自定义的会话顺序（侧栏拖拽）。
     *
     * <p>排序键独立于 {@code updated}，因此"会话有新输出"不会再把它顶到列表第一行——
     * 这正是拖拽排序要解决的问题。
     *
     * <p>语义（两个实现由下面的 default 方法共享，杜绝口径漂移）：
     * {@code ids} 里列出的会话按给定顺序排在前面，<b>未列出的</b>会话按当前相对序接在后面，
     * 最后整体重编号为连续的 1..N。刻意不"只改列出的那几条"——那会让新旧序号混用产生并列值，
     * 排序结果变得取决于实现的次要排序键，表现为"拖完顺序像掷骰子"。
     *
     * @param ids 会话 id 的顺序；null/空视为无效调用，直接忽略
     */
    default void setOrders(List<String> ids) {
        if (ids == null || ids.isEmpty()) return;
        List<Session> current = listSessions();
        Set<String> known = new java.util.HashSet<>();
        for (Session s : current) known.add(s.id());
        // LinkedHashSet：先按用户给的新序放入（顺带去掉重复 id），再把没提到的按原序补齐
        Set<String> merged = new java.util.LinkedHashSet<>();
        for (String id : ids) if (id != null && known.contains(id)) merged.add(id);
        for (Session s : current) merged.add(s.id());
        if (merged.isEmpty()) return;
        saveOrders(new ArrayList<>(merged));
    }

    /**
     * {@link #setOrders} 的落库原语：把入参顺序写成连续的 1..N，不做任何合并。
     * 只在 {@code SessionStore} 内部经由 {@link #setOrders} 调用。
     */
    void saveOrders(List<String> orderedIds);

    /**
     * 动态 Tokenizer 的两个累计值（S_t, S_c）落 session meta——重启后不回落冷启动 0.5。
     * 语义由 harness-context 的 TokenRatioEstimator 解释，存储层只当两个 double。
     */
    void saveRatioState(String sessionId, double sTokens, double sChars);

    /**
     * @return {S_t, S_c}；从未采样过（或库无此会话/列值无效）返回 null，调用方按冷启动处理。
     */
    double[] loadRatioState(String sessionId);

    /**
     * 改会话工作目录（用户可反复指定，对后续运行生效）。
     */
    void setWorkDir(String sessionId, String workDir);

    /**
     * always 审批持久化（重启仍有效）。[OC permission/saved.ts]
     */
    void saveGrant(String tool, String pattern);

    List<String[]> loadGrants();

    /**
     * todowrite 全量替换落库。[OC todo.ts:30-50]
     */
    void saveTodos(String sessionId, String todosJson);

    String loadTodos(String sessionId);

    /**
     * 把内存态真正落到持久介质 —— 进程退出前的最后一道闸（{@code FlushScope.PROCESS_EXIT} 用）。
     *
     * <p><b>为什么需要显式一步</b>：本接口所有写方法在返回时都已"写完"，但 SQLite 的 WAL 模式
     * 只保证数据进了 {@code -wal} 边文件，主库 {@code harness.db} 里可能还没有。进程被 {@code kill -9}
     * 或机器掉电时，未 checkpoint 的帧要等到<b>下一个</b>连接打开才回放；那之前用只读工具
     * （或把 db 单文件拷走取证）看到的就是旧快照 —— "数据没落库" most likely 是这个而不是真丢了。
     * 退出时主动回放一次，让 db 文件在任何时刻都是自洽可拷贝的。
     *
     * <p><b>默认实现是 no-op 而不是 abstract</b>：{@code InMemorySessionStore} 没有"介质"可言
     * （进程死了数据本就该消失，那是 {@code --mem} 的语义），内存实现继承空体即可，
     * 不必为一个假的"成功"报告多写一遍代码。两个实现都覆盖它时以覆盖为准。
     *
     * @param deadlineMs 绝对截止时刻（{@code System.currentTimeMillis()} 口径）。
     *                   重活（如 {@code VACUUM}）应在超点时放弃，不要拖住 JVM 退出。
     * @return 一句人话描述做了什么（进 flush 报告与日志）；无操作返回 {@code null}
     */
    default String checkpoint(long deadlineMs) {
        return null;
    }

}
