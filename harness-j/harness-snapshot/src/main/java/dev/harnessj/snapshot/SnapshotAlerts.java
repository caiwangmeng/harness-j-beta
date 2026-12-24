package dev.harnessj.snapshot;

/**
 * 快照层的可观测出口（模块内自定义 sink，刻意不依赖 harness-event）。
 *
 * <p>为什么在模块里自己定义一套而不是直接 {@code bus.publish(...)}：概要设计 P10 要求附属能力
 * 整块可摘除。若 snapshot 反向 import event 模块，就形成「横切能力互相牵住」的环——摘除时要先
 * 拆依赖，摘不干净。所以这里只定义纯 POJO + 函数式接口，<b>要不要翻译成 EventBus 事件属于装配层
 * 决策</b>（Assemble 里一行 {@code sg.setAlertSink(a -> bus.publish(...))}），不注册就只落日志。
 *
 * <p>接不上总线也不等于没观测：每条告警同时写 log，本模块的 {@link SnapshotHealth} 也保留最近若干条，
 * 事后能回答「这个工作区的快照是什么时候、因为什么废掉的」——12-22 那次事故当时只能靠翻 WARN 日志
 * 与 ref 缺失反推，就是因为缺这层结构化留痕。
 */
public final class SnapshotAlerts {

    /** 告警类别。装配层据此决定映射成什么事件/什么级别。 */
    public enum Kind {
        /** 策略性关闭：家目录工作区、无 git、或 {@code -Dharness.snapshot.disable}。硬关闭，不自愈。 */
        OFF,
        /** ref 写失败：该快照无锚点，gc 后会丢（原实现只 warn，且调用方仍以为成功）。 */
        REF_FAIL,
        /** 本轮 step ref 没锚上，已主动弃帧、未污染链头——「最坏只丢一帧」的正面证据。 */
        RESCUE,
        /** 连续失败达阈值，本工作区快照进入熔断（冷却后自动恢复）。 */
        BREAK,
        /** 熔断冷却到期，快照能力恢复。 */
        RECOVER,
        /** 回收被跳过（体积未达闸门 / 退避期内 / 与 track 撞车）。 */
        GC_SKIP,
        /** 回收完成。 */
        GC_DONE,
        /** 回收失败——不影响快照可用性，只影响磁盘占用。 */
        GC_FAIL,
        /** 断链时旧 ref 没删干净，因此本轮不回收（避免误删仍被引用的对象）。 */
        STALE_REFS,
        /** 从 ref 水合链头失败（进程重启后旧 ref 缺失等）。 */
        HYDRATE_FAIL
    }

    public enum Level {
        INFO, WARN
    }

    /**
     * 一条快照层告警。
     *
     * @param workTree  哪个工作区（熔断按工作区隔离，必须带这个才能定位影响面）
     * @param sessionId 哪个会话链；可为 null（实例级动作，如 init/回收）
     * @param commit    涉及的快照 hash；可为 null
     * @param step      涉及的步号；无则 0
     * @param detail    人可读原因（含 git 原始报错片段）
     */
    public record Alert(Level level, Kind kind, String workTree, String sessionId,
                        String commit, int step, String detail, long at) {

        public static Alert of(Level level, Kind kind, String workTree, String sessionId,
                               String commit, int step, String detail) {
            return new Alert(level, kind, workTree, sessionId, commit, step, detail, System.currentTimeMillis());
        }
    }

    /** 订阅口。实现必须自己保证不抛（本模块侧也做了兜底，但不指望它）。 */
    @FunctionalInterface
    public interface Sink {
        void on(Alert alert);
    }

    /** 默认空实现：未注册 sink 时走这条，零开销。 */
    public static final Sink NOOP = a -> {
    };

    private SnapshotAlerts() {
    }
}
