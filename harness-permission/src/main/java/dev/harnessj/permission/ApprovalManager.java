package dev.harnessj.permission;

import dev.harnessj.common.EngineDefaults;
import dev.harnessj.ctx.Ctx;
import dev.harnessj.event.EventBus;
import dev.harnessj.event.Events;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * 高危审批：挂起当前线程 → 发 PermissionAsked 事件（飞书卡片 / CLI 提示）→ 等 approve/reject 唤醒。
 * [JC F-17][OC permission/index.ts:67-166][详细设计 §6.4]
 *
 * <p>taskId = ToolCallID（天然唯一）。reject 级联拒绝同 session 全部 pending。
 *
 * <p><b>会话隔离 + 可重放</b>：挂起态带绝对时间戳（askedAt/deadlineAt/reason）并能按会话查询
 * （{@link #snapshot(String)}）。因为 Web 端 SSE 按 session 过滤事件且每 5 分钟主动断流——
 * 页面切到别的会话就收不到本会话的 PermissionAsked。若只靠"事件当场送达"，审批必然超时、
 * 整轮作废（实测扔掉过 33 轮 / 53 轮）。入口层因此要能主动拉取待办并重建卡片。
 *
 * <p><b>到期前提醒</b>：{@link Events.PermissionReminder} 在 deadline 前
 * {@link EngineDefaults#DEF_APPROVAL_REMIND_LEAD_MS} 再推一次，前端据此弹系统通知/标题闪烁。
 */
public final class ApprovalManager {

    private static final dev.harnessj.log.Log log = dev.harnessj.log.Logs.get(ApprovalManager.class);

    private final EventBus bus;
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    /** 每条审批的到期提醒任务；终结时必须取消，否则会对已结束的审批发幽灵提醒。 */
    private final Map<String, Future<?>> reminders = new ConcurrentHashMap<>();
    /**
     * 共享调度器：一条 daemon 平台线程搞定全部提醒计时。
     * 不按审批起线程（长跑会话会堆积），也不用虚拟线程 —— ScheduledExecutorService
     * 需要一个不会被卸载掉的载体线程，虚拟线程在 park 等待定时任务时会拖住 carrier。
     */
    private static final ScheduledExecutorService SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(daemonFactory());
    private volatile PermissionEngine grantSink;

    public ApprovalManager(EventBus bus) {
        this.bus = bus;
    }

    /** daemon：不能阻止 JVM 退出（CLI 单次 run 结束就要走）。 */
    private static ThreadFactory daemonFactory() {
        return r -> {
            Thread t = new Thread(r, "h-approval-sched");
            t.setDaemon(true);
            return t;
        };
    }

    /**
     * 阻塞等待审批。ctx 取消或超时返回 DENY。
     *
     * <p><b>先查引擎再问人</b>：调用点只负责"这里可能要问"，真正要不要问由规则说了算。
     * 历史缺陷是 request 直接入队、全程不查规则，于是绕过引擎预检的调用点（doom_loop 就是
     * 典型）即使用户点了"总是允许"、grant 也落库了，下次照弹——实测库里 {@code doom_loop/*}
     * 被批 25 次、一次都没生效，白写 25 行 grant_row。ALLOW 直接放行、DENY 直接拒绝，
     * 只有仍是 ASK 才挂起等人。
     *
     * <p>bash 必须走 {@code decideCommand}（拆链逐段）而非 {@code decide}：调用点传进来的
     * resource 是未拆的整条命令，用 decide 匹配 {@code "rm *"} 会漏判，
     * {@code ls && rm -f x} 就被静默放行了。与 {@link #autoSatisfy} 同构。
     */
    public Rule.Decision request(Ctx ctx, String requestId, String sessionId, String tool, String resource,
                                 String reason, long timeoutMs) {
        PermissionEngine eng = grantSink;
        if (eng != null) {
            Rule.Decision d = "bash".equals(tool) ? eng.decideCommand(resource) : eng.decide(tool, resource);
            if (d.action() != Rule.Action.ASK) {
                log.debug("审批被规则短路 tool={} -> {}（未打扰人工）", tool, d.action());
                return d;
            }
        }
        long askedAt = System.currentTimeMillis();
        long deadlineAt = askedAt + Math.max(0L, timeoutMs);
        CompletableFuture<Rule.Decision> f = new CompletableFuture<>();
        pending.put(requestId, new Pending(sessionId, tool, resource, reason, askedAt, deadlineAt, f));
        bus.publish(new Events.PermissionAsked(requestId, sessionId, tool, resource, reason, askedAt, deadlineAt));
        scheduleReminder(requestId, sessionId, tool, resource, deadlineAt, timeoutMs);
        Runnable cancelHook = () -> f.complete(Rule.Decision.deny("已取消"));
        ctx.onCancel(cancelHook);
        try {
            return f.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException te) {
            bus.publish(new Events.PermissionResolved(requestId, false, "timeout", sessionId));
            return Rule.Decision.deny("审批超时，视为拒绝");
        } catch (Exception e) {
            return Rule.Decision.deny("审批中断: " + e.getMessage());
        } finally {
            pending.remove(requestId);
            cancelReminder(requestId);
        }
    }

    /**
     * 到期前提醒。lead 取 {@link EngineDefaults#DEF_APPROVAL_REMIND_LEAD_MS}，
     * 但不超过等待时长的一半（超时阈值被调得很短时，仍要在中途提醒到）。
     */
    private void scheduleReminder(String requestId, String sessionId, String tool, String resource,
                                  long deadlineAt, long timeoutMs) {
        if (timeoutMs <= 0) return;
        long lead = Math.min(EngineDefaults.DEF_APPROVAL_REMIND_LEAD_MS, Math.max(1000L, timeoutMs / 2));
        long fireIn = Math.max(0L, timeoutMs - lead);
        try {
            Future<?> fu = SCHEDULER.schedule(() -> {
                if (pending.containsKey(requestId)) {
                    bus.publish(new Events.PermissionReminder(requestId, sessionId, tool, resource,
                            Math.max(0L, deadlineAt - System.currentTimeMillis()), deadlineAt));
                }
            }, fireIn, TimeUnit.MILLISECONDS);
            reminders.put(requestId, fu);
        } catch (RuntimeException bad) {
            // 提醒只是增强，调度失败（线程池已关等极端情况）不能影响审批本身。
        }
    }

    private void cancelReminder(String requestId) {
        Future<?> fu = reminders.remove(requestId);
        if (fu != null) fu.cancel(false);
    }

    /**
     * 由入口层（CLI approve/reject、飞书口令）调用唤醒。
     */
    public void resolve(String requestId, Reply reply, String tool) {
        resolve(requestId, reply, tool, null, null);
    }

    /**
     * @param callerSessionId 发起批准的会话；非空时校验归属，防跨会话越权批准。
     *                        CLI/飞书等无会话上下文的入口传 null（不受限）。
     */
    public void resolve(String requestId, Reply reply, String tool, String alwaysPattern, String callerSessionId) {
        Pending p = pending.get(requestId);
        if (p == null) return;   // 已终结（超时/取消/重复点击）：幂等静默
        if (callerSessionId != null && !callerSessionId.isBlank()
                && !callerSessionId.equals(p.sessionId())) {
            return;   // 跨会话批准 = 绕过该会话隔离；入口层据 owner() 先拦并回 403
        }
        pending.remove(requestId);
        cancelReminder(requestId);
        String sid = p.sessionId();
        Rule.Decision d = switch (reply) {
            case APPROVE_ONCE -> {
                bus.publish(new Events.PermissionResolved(requestId, true, "once", sid));
                yield Rule.Decision.allow();
            }
            case APPROVE_ALWAYS -> {
                PermissionEngine e = grantSink;
                String t = tool != null ? tool : p.tool();
                // 记忆粒度：bash 按 arity 前缀（git checkout * 而非整条），其余按工具级。[OC arity]
                // 授权记忆刻意保持「全局」（跨会话/跨重启有效），非 per-session——已确认的设计选择：
                // 否则每开一个会话都要重批 git/rm，代价远大于隔离收益。
                String pat = alwaysPattern != null ? alwaysPattern
                        : "bash".equals(t) ? ArityTable.prefix(
                        ShellParser.split(p.resource()).isEmpty() ? p.resource()
                                : ShellParser.split(p.resource()).get(0))
                        : "*";
                if (e != null) {
                    e.grant(t, pat, true);
                }
                // 新规则可能已覆盖同 session 其它 pending → 自动放行（防连环弹窗）。
                // autoSatisfy 只处理同会话，是"一次授权顺带解决本会话内的重复请求"，
                // 与上面的全局 grant 是两回事。[OC index.ts:150-166]
                autoSatisfy(sid, requestId);
                bus.publish(new Events.PermissionResolved(requestId, true, "always", sid));
                yield Rule.Decision.allow();
            }
            case REJECT -> {
                // reject 级联拒绝同 session 全部 pending。[OC index.ts:129-138]
                rejectSession(sid, "人工拒绝", requestId);
                bus.publish(new Events.PermissionResolved(requestId, false, "reject", sid));
                yield Rule.Decision.deny("人工拒绝了该操作，请优雅收尾而非重试");
            }
        };
        p.future().complete(d);
    }

    /**
     * 绑定授权落库通道（装配层调用）。
     */
    public void bindGrant(PermissionEngine e) {
        this.grantSink = e;
    }

    /**
     * 一条挂起中的审批（入口层 /api/pending 的返回单元，前端据此重建完整卡片）。
     *
     * @param askedAt    发起时刻（epoch ms）
     * @param deadlineAt 超时判定点（epoch ms）；0 = 无截止
     */
    public record PendingApproval(String requestId, String sessionId, String tool, String resource,
                                  String reason, long askedAt, long deadlineAt) {
    }

    /**
     * 某会话当前挂起的审批快照——页面刷新、切走再切回、SSE 断开期间错过事件，
     * 都靠它重建审批卡片（"可重放"的服务端侧支点）。
     *
     * @param sessionId null/空 = 返回全部会话（会话列表"在等你"角标用）
     */
    public List<PendingApproval> snapshot(String sessionId) {
        List<PendingApproval> out = new ArrayList<>();
        for (Map.Entry<String, Pending> en : pending.entrySet()) {
            Pending p = en.getValue();
            if (sessionId == null || sessionId.isBlank() || sessionId.equals(p.sessionId())) {
                out.add(new PendingApproval(en.getKey(), p.sessionId(), p.tool(), p.resource(),
                        p.reason(), p.askedAt(), p.deadlineAt()));
            }
        }
        out.sort((a, b) -> Long.compare(a.askedAt(), b.askedAt()));
        return out;
    }

    /**
     * 某条挂起审批归属的会话 id（入口层越权校验用）。
     *
     * @return 会话 id；requestId 已终结或不存在时返回 null
     */
    public String owner(String requestId) {
        Pending p = pending.get(requestId);
        return p == null ? null : p.sessionId();
    }

    private void autoSatisfy(String sessionId, String exceptId) {
        if (grantSink == null || sessionId == null) return;
        pending.forEach((id, q) -> {
            if (sessionId.equals(q.sessionId()) && !id.equals(exceptId)) {
                Rule.Decision d = "bash".equals(q.tool())
                        ? grantSink.decideCommand(q.resource())
                        : grantSink.decide(q.tool(), q.resource());
                if (d.allowed()) {
                    pending.remove(id);
                    cancelReminder(id);
                    q.future().complete(Rule.Decision.allow());
                    bus.publish(new Events.PermissionResolved(id, true, "auto", sessionId));
                }
            }
        });
    }

    /**
     * 级联拒绝同会话的其它挂起审批。
     *
     * @param exceptId 正在被 resolve 的那条（由调用方自己发事件，避免重复）；null = 全发
     */
    private void rejectSession(String sessionId, String why, String exceptId) {
        if (sessionId == null) return;
        pending.forEach((id, p) -> {
            if (sessionId.equals(p.sessionId()) && !id.equals(exceptId)) {
                pending.remove(id);
                cancelReminder(id);
                p.future().complete(Rule.Decision.deny(why));
                bus.publish(new Events.PermissionResolved(id, false, "cancelled", sessionId));
            }
        });
    }

    public int pendingCount() {
        return pending.size();
    }

    /**
     * 某会话挂起的审批数（入口层算"在等你"角标用）。
     *
     * @param sessionId null/空 = 全部会话
     */
    public int pendingCount(String sessionId) {
        return snapshot(sessionId).size();
    }

    /**
     * 按会话聚合的挂起审批数（一次遍历得出，供 {@code /api/sessions}、{@code /api/waiting} 用）。
     *
     * <p>不做逐会话调 {@link #pendingCount(String)}：那是每问一次就全表扫一遍，会话数一多，
     * 前端几秒一次的侧栏轮询会把 pending 表扫成热点。
     *
     * <p>返回值<b>含</b> {@code sub-*}（子智能体会话）——本类不做归因判断，交给入口层决定怎么展示。
     * 注意子智能体复用同一个 ApprovalManager 且 Session 里没有 parentSessionId 字段，
     * 所以 {@code sub-*} 的挂起审批无法折算到父会话；入口层把它单列成 orphan 计数提示出来（见
     * {@code ServeCommand} 的 {@code /api/waiting}），而不是静默烂到超时。
     */
    public Map<String, Integer> counts() {
        Map<String, Integer> out = new HashMap<>();
        for (Pending p : pending.values()) {
            if (p.sessionId() == null) continue;
            out.merge(p.sessionId(), 1, Integer::sum);
        }
        return out;
    }

    /**
     * 外部(如 /api/stop)按会话清理挂起审批。
     */
    public void cancelSession(String sessionId, String why) {
        rejectSession(sessionId, why, null);
    }

    public enum Reply {APPROVE_ONCE, APPROVE_ALWAYS, REJECT}

    private record Pending(String sessionId, String tool, String resource, String reason,
                           long askedAt, long deadlineAt,
                           CompletableFuture<Rule.Decision> future) {
    }
}
