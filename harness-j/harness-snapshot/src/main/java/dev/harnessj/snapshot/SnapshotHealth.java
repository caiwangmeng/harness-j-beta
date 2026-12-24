package dev.harnessj.snapshot;

import java.util.List;

/**
 * 快照能力健康态——回答「这个工作区现在到底能不能撤销、为什么不能」。
 *
 * <p>为什么需要它：12-22 那次熔断，外部完全看不出来。{@code track()} 返回 null 时引擎照常跑，
 * 前端照常显示「可撤销」，直到用户真去点撤销才发现链停在几小时前。原实现把熔断状态藏在一个
 * {@code disabled} 布尔里，连"从哪一轮开始废的、失败了几次"都答不上。
 *
 * <p>本类型是纯值对象，不带行为——快照模块摘掉时它跟着走，不会在核心留下引用。
 *
 * @param available                当前是否可打快照（熔断中/无 git/被 disable 均为 false）
 * @param circuitBroken            是否因连续失败进入熔断（区别于「本来就没开」）
 * @param consecutiveSoftFailures  当前累计的软失败次数，达 {@link SnapshotPolicy#breakAfterSoftFailures()} 即熔断
 * @param trackedSteps             本工作区已留下的快照步数（所有会话链合计，体积闸门参考）
 * @param shadowBytes              影子仓占用字节（含松散对象与 pack）
 * @param reason                   available=false 时的人话原因
 * @param recentAlerts             最近若干条告警（有界，非全量日志）
 */
public record SnapshotHealth(boolean available, boolean circuitBroken, int consecutiveSoftFailures,
                             int trackedSteps, long shadowBytes, String reason,
                             List<SnapshotAlerts.Alert> recentAlerts) {

    public static SnapshotHealth disabled(String why) {
        return new SnapshotHealth(false, false, 0, 0, 0L, why, List.of());
    }

    /** 一句话健康摘要，给日志和 /api 用。 */
    public String summary() {
        String state = available ? "ok" : (circuitBroken ? "熔断中" : "关闭");
        return state + "(" + reason + ") steps=" + trackedSteps
                + ",fails=" + consecutiveSoftFailures + ",size=" + (shadowBytes / 1024) + "KiB";
    }
}
