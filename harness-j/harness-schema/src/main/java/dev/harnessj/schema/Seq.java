package dev.harnessj.schema;

/**
 * 消息在会话内的游标（store 的 {@code message.seq} 列）。
 *
 * <p>放 schema 层而不是 store 层，是为了让序列化层（{@link MessageJson}）与调用方能引用这个类型，
 * 而不必反向依赖 {@code harness-store}——依赖方向是 store → schema → common（DependencyGateTest 会把
 * 越界 import 判红）。seq 只存在于库里，{@code MessageJson.toJson} 的输出里没有它，
 * 因此分页历史必须靠本类型把「游标」和「消息」一起带出来。
 *
 * @param value   会话内单调递增的游标（从 {@code StoreDefaults.DEF_SEQ_START}=1 开始）
 * @param message 该游标上的消息
 */
public record Seq(long value, Message message) {

    /**
     * 是否算「一轮的起点」：一条非 observation 的 USER 消息开启一轮。
     *
     * <p>必须排除 observation（Role=USER 但带 toolCallId 的工具结果）——否则一次任务里的每个工具
     * 返回都会被当成一轮，页大小就彻底失真了。前端 §4.1 的 {@code .wrap.turn} 按同一口径分组。
     */
    public boolean turnStart() {
        return message != null && message.role() == Message.Role.USER && !message.isObservation();
    }
}
