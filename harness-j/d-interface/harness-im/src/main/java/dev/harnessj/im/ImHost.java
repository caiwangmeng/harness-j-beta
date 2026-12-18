package dev.harnessj.im;

import java.util.Map;

/**
 * 宿主回调（由 harness-cli 的 {@code ImBridge} 实现）：通道把入站事件交进来，宿主负责路由到引擎。
 *
 * <p>契约层定义"宿主能做什么"而不是"宿主怎么做"，于是实现层完全不认识 AgentEngine / ApprovalManager，
 * 也就没法在通道代码里偷偷直接操作引擎（那会绕开 busy 表与越权校验——Web 端已踩过这类坑）。
 *
 * <p>线程约定：这些方法可能在通道的回调线程上被调用，<b>宿主自己负责</b>把耗时动作（跑一轮）
 * 扔到虚拟线程，实现层不要在这里做长阻塞。
 */
public interface ImHost {

    /** 配置（通道实现启动时读一次，用于域名/白名单/节流等）。 */
    ImConfig config();

    /**
     * 收到一条入站消息。宿主据文本决定：斜杠指令 / 新任务 / 运行中注入。
     *
     * @param chatId 会话/群 id（宿主自己查 chat→session 映射，通道层不碰持久化）
     */
    void onMessage(ImInbound msg);

    /**
     * 卡片按钮被点击。
     *
     * @param chatId    卡片所在会话
     * @param messageId 被点击的卡片消息 id（宿主可据此把卡片刷成"已处理"）
     * @param action    {@code ImCard.Button.value} 里的 action 字段
     * @param value     按钮的全部回调载荷
     */
    void onCardAction(String chatId, String messageId, String action, Map<String, String> value);

    /**
     * 宿主主动请求通道刷新某张待办卡片（通常是超时提醒/已被别处处理）。
     * 通道实现若已断开应静默忽略。
     */
    void onPendingRefresh();

    /** 通道侧异常/断线上报（宿主记日志，不影响其他功能）。 */
    void onChannelError(String where, Throwable err);
}
