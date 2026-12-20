package dev.harnessj.im;

/**
 * IM 通道 SPI：由实现层（{@code d-impl/harness-im-feishu}）提供，经 {@link ImChannelLoader} 发现。
 *
 * <p>核心模块只面向本接口编程 ⇒ 删掉实现 jar 或在配置里关掉，工程照常运行（CR-11.3 试金石）。
 *
 * <p>生命周期：{@code start(host)} → 长连接建立、事件回调开始流向 host → {@code close()} 幂等收尾。
 * 通道自身<b>不做</b>会话串行（{@code ImConfig.serializeChat=false} 是默认）——同会话单 run 的约束
 * 由 harness-cli 的 busy 表统一保证，两层都开只会叠加延迟。
 */
public interface ImChannel extends AutoCloseable {

    /** 通道名（日志与状态展示用），如 {@code feishu}。 */
    String name();

    /**
     * 启动连接。必须<b>非阻塞</b>返回（长连接握手放通道内部线程），失败抛异常由装配层降级为 warn。
     *
     * @param host 宿主回调：入站消息与卡片动作都经它进入引擎
     */
    void start(ImHost host) throws Exception;

    boolean isConnected();

    /** 发一条普通文本（自动分片由实现层负责，宿主不关心平台上限）。 */
    void sendText(String chatId, String text) throws Exception;

    /**
     * 发一段 markdown（指令回执、历史摘要用）。
     *
     * <p>默认退回纯文本：不是每家通道都有 markdown 消息类型，且"能看清内容"比"渲染好看"重要。
     * 飞书实现覆盖它走 markdown 消息——否则 {@code **加粗**} 会被原样显示成星号。
     */
    default void sendMarkdown(String chatId, String markdown) throws Exception {
        sendText(chatId, markdown);
    }

    /** 发一张交互卡片；返回平台消息 id（后续 {@link #updateCard} 要用它定位）。 */
    String sendCard(String chatId, ImCard card) throws Exception;

    /** 原地更新卡片（审批点完改成「已批准」）。实现层内部吞异常——刷状态失败不该影响审批已生效的事实。 */
    void updateCard(String messageId, ImCard card);

    /**
     * 开一个流式回答句柄（对应"AI 边生成边改同一条消息"）。
     *
     * <p>宿主用法：{@code try (ImReply r = channel.openReply(chatId)) { r.append(chunk); ... r.finish(md); }}
     * 节流（时间/字符增量双门槛）是实现层的职责，宿主按事件节奏无脑 append 即可。
     */
    ImReply openReply(String chatId) throws Exception;

    /** 机器人自身 open_id（{@code requireMention} 判定与「@自己」过滤要用）。未连接返回 null。 */
    String botOpenId();

    /** 状态摘要一行（{@code /status} 命令与日志用）。 */
    default String describe() {
        return name() + (isConnected() ? " 已连接" : " 未连接");
    }

    /**
     * 连接<b>活性</b>快照（看门狗与网页管理台用）。空表=该通道不提供。
     *
     * <p>为什么不能只用 {@link #isConnected()}：实测长连接会<b>假活</b>——TCP 仍 Established、
     * 平台侧早已把我们这条 device_id 摘掉，于是 {@code isConnected()} 恒 true，而事件一条不进
     * （现象是"菜单点了、消息发了都毫无反应"，日志里连一行错误都没有）。
     * 所以活性要看<b>两个正交信号</b>：
     * <ul>
     *   <li>{@code lastInboundMs}：最后一次<b>任何</b>入站事件（含被策略拒绝的）的时间，
     *       0=本次启动以来从没收到；</li>
     *   <li>{@code heartbeat}：底层心跳循环是否还在跑（{@code true/false/unknown}）。</li>
     * </ul>
     * "零入站 + 心跳在跑"＝只是没人用（不该报警）；"零入站 + 心跳已停"＝假死（该报警）。
     * 只看前者会夜间盘误报，只看后者永远不会发现——两个都得给宿主。
     */
    default java.util.Map<String, String> liveness() {
        return java.util.Map.of();
    }

    @Override
    void close();

    /**
     * 流式回复句柄：一次"提问 → 生成 → 定稿"对应一个实例。
     * 实现层须保证 {@link #append} 高频调用下不炸（内部缓冲 + 节流），{@link #finish} 幂等。
     */
    interface ImReply extends AutoCloseable {
        /** 追加增量文本（未达节流阈值时只进缓冲区，不发请求）。 */
        void append(String delta);

        /** 整段覆盖当前内容（引擎把一轮的最终答案交给它时用于"一次性渲染 markdown"）。 */
        void setContent(String markdown);

        /** 定稿：把最终内容落定并结束流式态。{@code null} 视为无变更收尾。 */
        void finish(String finalMarkdown);

        /** 失败收尾：把消息标成错误态，别留一条永远"思考中"的消息。 */
        void fail(String reason);

        boolean finished();

        /** 未显式 finish 时默认按已缓冲内容定稿（幂等）。 */
        @Override
        void close();
    }
}
