package dev.harnessj.observability;

import dev.harnessj.common.EngineDefaults;
import dev.harnessj.event.EventBus;
import dev.harnessj.event.Events;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * 在途 run 台账 —— "停进程时还有谁在跑、要不要等它收尾"的唯一真源。
 *
 * <p><b>为什么靠事件订阅而不是让引擎显式登记</b>（CR-2 / CR-11.2）：核心代码不该调用观测件，
 * 引擎更不该知道"有人在数我跑了几轮"。{@code RunStarted/RunDone} 本来就是 run 的权威边界，
 * 而 {@code AgentEngine.run} 已经保证「要么正常发 RunDone、要么在 catch 里补发」（见其类内注释），
 * 所以订阅得到的现场与引擎实际状态一致。子会话（{@code sub-} 前缀）不计：它没有独立进程边界，
 * 父 run 收尾时子的 {@code task} 调用自然结束。
 *
 * <p><b>它解决的真实问题</b>：{@code harness-j-stop.sh} 发 SIGTERM 时，正在跑的 run 手里可能有
 * 半截 assistant 消息（工具跑完但 observation 尚未回填）。直接退出＝库里留下一条永不终态的
 * tool part，下次进这个会话就是一条"有 tool_use 无 tool_result"的坏历史。正确姿势是：
 * 取消（协作式）→ 让引擎自己走完安全落库那条路径 → 等它退出 → 再关库。本类提供
 * "取消" 与 "等" 两个动作，取消的具体做法由入口层注入（serve 要连审批/提问一起解挂，CLI 不用）。
 *
 * <p><b>无消费者时的行为</b>：{@code attach()} 没被调用就永远是空表；{@link #settle} 立刻返回。
 * 不注册不报错，与 {@link TimingCollector} 同口径（观测件缺席不得影响主流程）。
 */
public final class RunLedger {

    private static final dev.harnessj.log.Log log = dev.harnessj.log.Logs.get(RunLedger.class);

    /** 轮询等待的间隔（毫秒）。20ms 已远小于人眼与预算粒度，再密只是白烧 CPU。 */
    private static final long POLL_MS = 20L;

    private final EventBus bus;
    /** sessionId → 该 run 的起点（epoch ms）。值本身只用于日志归因。 */
    private final Map<String, Long> live = new ConcurrentHashMap<>();
    private volatile Consumer<String> canceller;

    public RunLedger(EventBus bus) {
        this.bus = bus;
    }

    /**
     * 挂到事件总线（装配时调用一次）。
     *
     * <p>用 {@code subscribeAll} 而不是分类型订阅：{@code RunDone} 与 {@code RunStarted} 必须
     * 走同一条判据（{@code isTopLevel}），拆两个订阅者就会在两处维护"什么叫子会话"。
     */
    public RunLedger attach() {
        bus.subscribeAll(e -> {
            try {
                if (e instanceof Events.RunStarted r) {
                    String sid = nz(r.sessionId());
                    if (isTopLevel(sid)) live.put(sid, System.currentTimeMillis());
                } else if (e instanceof Events.RunDone d) {
                    live.remove(nz(d.sessionId()));
                }
            } catch (Throwable bad) {
                // 台账是旁路：它自己炸了不能把 run 带下水（CR-7）。
                log.debug("run 台账记账失败 {}：{}", e.getClass().getSimpleName(), bad.toString());
            }
        });
        return this;
    }

    /**
     * 注入取消动作（入口层）。参数是要取消的会话 id。
     *
     * <p>命名用 {@code bindCancel} 而不是 {@code onCancel}：后者会被读成"注册一个取消回调"
     * （{@code Ctx.onCancel} 就是这个意思），而这里是反过来的——<b>台账拿到取消别人的能力</b>。
     *
     * <p>没注入时 {@link #settle} 只等不催 —— 例如 CLI 单次 run 的收尾，那时本来就没有在途 run，
     * 取消动作也无从定义（引擎的 Ctx 在 Main 的局部变量里）。
     */
    public void bindCancel(Consumer<String> canceller) {
        this.canceller = canceller;
    }

    public int liveCount() {
        return live.size();
    }

    /** 当前在途的顶层会话 id（快照，非视图）：调用方要在取消/等待<b>之前</b>取，用作现场记录。 */
    public List<String> liveSessions() {
        return new ArrayList<>(live.keySet());
    }

    public boolean isLive(String sessionId) {
        return sessionId != null && live.containsKey(sessionId);
    }

    /**
     * 请求所有在途 run 收尾，并在预算内等它们真的落库完毕。
     *
     * <p>策略：<b>先取消、再等，等到点就放手</b>。放手不等于数据丢了 ——
     * {@link TimingCollector#sealUnfinished(String, String, int)} 会在我们后面把这些没走完的
     * 现场封存落库；顺序不能反（先封存再等，等回来的 RunDone 又会写一条，观测就重复计了）。
     *
     * <p><b>只有进程退出档该调它</b>（注册处由 {@link FlushCoordinator#exitOnly} 兜住）。
     * 刻意不提供"只取消某个会话"的重载：单轮收尾（RUN_END）无权取消任何东西 ——
     * serve 是多会话并发的，A 答完话顺手把 B 正在跑的 run 打断，表现为 B 那一轮莫名其妙提前结束，
     * 比少落一条观测严重得多。停某个会话请走入口层的 {@code /api/stop}，不经过这里。
     *
     * @param deadlineMs 绝对截止时刻；{@code <= now} 表示只发取消不等
     * @return 到点时仍在途的会话 id（空表 = 全部干净收尾）
     */
    public List<String> settle(long deadlineMs) {
        Consumer<String> cancel = canceller;
        List<String> targets = liveSessions();
        if (!targets.isEmpty() && cancel != null) {
            log.info("run 台账请求 {} 个在途 run 收尾：{}", targets.size(), targets);
            for (String sid : targets) {
                try {
                    cancel.accept(sid);
                } catch (Throwable bad) {
                    // 一个会话取消失败不影响其余（serve 的取消会顺带解挂审批，那里抛异常多是库写失败）。
                    log.warn("取消在途 run 失败 sid={} budgetLeft={}ms：{}", sid,
                            deadlineMs - System.currentTimeMillis(), bad.toString());
                }
            }
        }
        // 等：live 由 RunDone 订阅摘除，所以"空表"就是"引擎已走完 finally 落库"。
        while (System.currentTimeMillis() < deadlineMs) {
            if (live.isEmpty()) return List.of();
            sleep();
        }
        List<String> left = liveSessions();
        if (!left.isEmpty()) {
            // WARN 而不是静默：这些会话的半截状态将由兜底路径封存，事后要能在日志里指认。
            log.warn("在途 run 未在预算内收尾，交给兜底封存：{} 剩余预算={}ms", left,
                    Math.max(0, deadlineMs - System.currentTimeMillis()));
        }
        return left;
    }

    private static void sleep() {
        try {
            Thread.sleep(POLL_MS);
        } catch (InterruptedException ie) {
            // hook 线程被打断：不再等，把现场交回调用方（绝不吞掉中断位）。
            Thread.currentThread().interrupt();
            return;
        }
    }

    /**
     * 是否算"顶层 run"。判据与 {@link TimingCollector} 一致：{@code sub-} 前缀只作兜底，
     * 真正的父子映射由 {@link Events.SubagentStarted} 维护 —— 台账不需要它，因为子会话从不
     * 独立占住进程退出（父 run 没结束，进程就不算干净）。
     */
    private static boolean isTopLevel(String sid) {
        return !sid.isEmpty() && !sid.startsWith(EngineDefaults.DEF_SUB_SESSION_PREFIX);
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
