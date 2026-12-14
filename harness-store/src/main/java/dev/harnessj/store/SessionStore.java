package dev.harnessj.store;

import dev.harnessj.schema.Message;
import dev.harnessj.schema.Part;

import java.util.List;
import java.util.Optional;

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
     */
    List<Message> messages(String sessionId);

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
}
