package dev.harnessj.permission;

import dev.harnessj.ctx.Ctx;
import dev.harnessj.event.EventBus;
import dev.harnessj.event.Events;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 高危审批：挂起当前线程 → 发 PermissionAsked 事件（飞书卡片 / CLI 提示）→ 等 approve/reject 唤醒。
 * [JC F-17][OC permission/index.ts:67-166][详细设计 §6.4]
 *
 * <p>taskId = ToolCallID（天然唯一）。reject 级联拒绝同 session 全部 pending。
 */
public final class ApprovalManager {

    private final EventBus bus;
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private volatile PermissionEngine grantSink;

    public ApprovalManager(EventBus bus) {
        this.bus = bus;
    }

    /**
     * 阻塞等待审批。ctx 取消或超时返回 DENY。
     */
    public Rule.Decision request(Ctx ctx, String requestId, String sessionId, String tool, String resource,
                                 String reason, long timeoutMs) {
        CompletableFuture<Rule.Decision> f = new CompletableFuture<>();
        pending.put(requestId, new Pending(sessionId, tool, resource, f));
        bus.publish(new Events.PermissionAsked(requestId, sessionId, tool, resource, reason));
        Runnable cancelHook = () -> f.complete(Rule.Decision.deny("已取消"));
        ctx.onCancel(cancelHook);
        try {
            return f.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException te) {
            bus.publish(new Events.PermissionResolved(requestId, false, "timeout"));
            return Rule.Decision.deny("审批超时，视为拒绝");
        } catch (Exception e) {
            return Rule.Decision.deny("审批中断: " + e.getMessage());
        } finally {
            pending.remove(requestId);
        }
    }

    /**
     * 由入口层（CLI approve/reject、飞书口令）调用唤醒。
     */
    public void resolve(String requestId, Reply reply, String tool) {
        resolve(requestId, reply, tool, null);
    }

    /**
     * always 授权走 engine.grant(persist)——pattern 由调用方或资源前缀决定。[OC index.ts:142-166]
     */
    public void resolve(String requestId, Reply reply, String tool, String alwaysPattern) {
        Pending p = pending.remove(requestId);
        if (p == null) return;
        Rule.Decision d = switch (reply) {
            case APPROVE_ONCE -> {
                bus.publish(new Events.PermissionResolved(requestId, true, "once"));
                yield Rule.Decision.allow();
            }
            case APPROVE_ALWAYS -> {
                PermissionEngine e = grantSink;
                String t = tool != null ? tool : p.tool();
                // 记忆粒度：bash 按 arity 前缀（git checkout * 而非整条），其余按工具级。[OC arity]
                String pat = alwaysPattern != null ? alwaysPattern
                        : "bash".equals(t) ? ArityTable.prefix(
                        ShellParser.split(p.resource()).isEmpty() ? p.resource()
                                : ShellParser.split(p.resource()).get(0))
                        : "*";
                if (e != null) {
                    e.grant(t, pat, true);
                }
                // 新规则可能已覆盖同 session 其它 pending → 自动放行（防连环弹窗）。[OC index.ts:150-166]
                autoSatisfy(p.sessionId());
                bus.publish(new Events.PermissionResolved(requestId, true, "always"));
                yield Rule.Decision.allow();
            }
            case REJECT -> {
                // reject 级联拒绝同 session 全部 pending。[OC index.ts:129-138]
                rejectSession(p.sessionId(), "人工拒绝");
                bus.publish(new Events.PermissionResolved(requestId, false, "reject"));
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

    private void autoSatisfy(String sessionId) {
        if (grantSink == null) return;
        pending.forEach((id, q) -> {
            if (q.sessionId().equals(sessionId)) {
                Rule.Decision d = "bash".equals(q.tool())
                        ? grantSink.decideCommand(q.resource())
                        : grantSink.decide(q.tool(), q.resource());
                if (d.allowed()) {
                    pending.remove(id);
                    q.future().complete(Rule.Decision.allow());
                }
            }
        });
    }

    private void rejectSession(String sessionId, String why) {
        pending.forEach((id, p) -> {
            if (p.sessionId().equals(sessionId)) {
                pending.remove(id);
                p.future().complete(Rule.Decision.deny(why));
            }
        });
    }

    public int pendingCount() {
        return pending.size();
    }

    /**
     * 外部(如 /api/stop)按会话清理挂起审批。
     */
    public void cancelSession(String sessionId, String why) {
        rejectSession(sessionId, why);
    }

    public enum Reply {APPROVE_ONCE, APPROVE_ALWAYS, REJECT}

    private record Pending(String sessionId, String tool, String resource, CompletableFuture<Rule.Decision> future) {
    }
}
