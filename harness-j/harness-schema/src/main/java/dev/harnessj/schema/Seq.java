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
    /**
     * 轮边界（UI/统计轨）。
     *
     * <p><b>注意与 {@link Message#isHumanTurn()} 的口径差</b>：本判据仍含引擎注入
     * （reminder / 压缩续跑提示 / 子任务报告 / 压缩 marker），因为
     * {@code SessionStore.turnCount()} 的 SQL(JSON1) 主路径、Java 回退路径与前端分页
     * 三处都以此为准，改它需要同步改 SQL 表达式并会让 {@code totalTurns} 显示值变小。
     * 压缩/视图轨（{@code Compactor.protectStartByTurns}、{@code SummaryCompactor.turnStarts}）
     * 已改用 {@code isHumanTurn()}，因为那里错一轮就会把真人提问挤进摘要区——影响模型输入。
     * 两轨差异是有意保留的，见 引擎注入治理-实施清单-20261219.md §六。
     */
    public boolean turnStart() {
        return message != null && message.role() == Message.Role.USER && !message.isObservation();
    }
}
