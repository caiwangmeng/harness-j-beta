package dev.harnessj.ctx;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 全链路透传的上下文对象：取消 + 超时 + attributes + Span 挂载。
 * 一切接口第一个参数都是它。[JC 约束1][详细设计 §0]
 *
 * <p>取消语义：父取消 → 子级联取消（不反向传播）；虚拟线程下等价于 Go 的 context。
 * 长循环须周期性调用 {@link #isCancelled()} 协作式让出。
 */
public final class Ctx implements AutoCloseable {

    /**
     * Span 在 attributes 中的约定键，供 observability 层读写。
     */
    public static final String SPAN_KEY = "harness.span";

    private static final ScheduledExecutorService TIMER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "harness-ctx-timer");
                t.setDaemon(true);
                return t;
            });

    private final Ctx parent;
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final AtomicReference<String> reason = new AtomicReference<>("");
    private final long deadlineNanos;
    private final Map<String, Object> attrs;
    private final java.util.List<Runnable> cancelHooks = new java.util.concurrent.CopyOnWriteArrayList<>();

    private Ctx(Ctx parent, long deadlineNanos, Map<String, Object> attrs) {
        this.parent = parent;
        this.deadlineNanos = deadlineNanos;
        this.attrs = attrs;
    }

    public static Ctx background() {
        return new Ctx(null, Long.MAX_VALUE, Map.of());
    }

    /**
     * 带超时的子上下文；到期自动 cancel(reason=deadline-exceeded)。返回的 Ctx 应 try-with-resources。
     */
    public static Ctx withTimeout(Ctx parent, Duration d) {
        Ctx c = new Ctx(parent, System.nanoTime() + d.toNanos(), parent.attrs);
        ScheduledFuture<?> f = TIMER.schedule(() -> c.cancel("deadline-exceeded"), d.toNanos(), TimeUnit.NANOSECONDS);
        c.cancelHooks.add(() -> f.cancel(false));
        return c;
    }

    /**
     * 派生子上下文（继承父的取消与属性，无独立 deadline）。
     */
    public Ctx child() {
        return new Ctx(this, deadlineNanos, attrs);
    }

    public Ctx withAttribute(String key, Object value) {
        return new Ctx(this, deadlineNanos, Map.of(key, value));
    }

    /**
     * 注册取消回调；若已取消则立即执行。
     */
    public void onCancel(Runnable r) {
        if (isCancelled()) {
            r.run();
        } else {
            cancelHooks.add(r);
        }
    }

    public void cancel() {
        cancel("cancelled");
    }

    public void cancel(String why) {
        if (cancelled.compareAndSet(false, true)) {
            reason.set(why);
            for (Runnable r : cancelHooks) {
                try {
                    r.run();
                } catch (Exception ignore) {
                    /* 回调隔离 */
                }
            }
        }
    }

    public boolean isCancelled() {
        Ctx cur = this;
        while (cur != null) {
            if (cur.cancelled.get()) return true;
            if (cur.deadlineNanos != Long.MAX_VALUE && System.nanoTime() > cur.deadlineNanos) return true;
            cur = cur.parent;
        }
        return false;
    }

    public String cancelReason() {
        Ctx cur = this;
        while (cur != null) {
            if (cur.cancelled.get()) return cur.reason.get();
            cur = cur.parent;
        }
        return "";
    }

    public Object get(String key) {
        Ctx cur = this;
        while (cur != null) {
            Object v = cur.attrs.get(key);
            if (v != null) return v;
            cur = cur.parent;
        }
        return null;
    }

    public <T> T get(String key, Class<T> type) {
        Object v = get(key);
        return type.isInstance(v) ? type.cast(v) : null;
    }

    /**
     * 协作式：已取消则抛 CancelledException，用于快速打断阻塞循环。
     */
    public void checkCancelled() {
        if (isCancelled()) throw new CancelledException(cancelReason());
    }

    @Override
    public void close() {
        cancel("closed");
    }

    public static final class CancelledException extends RuntimeException {
        public CancelledException(String reason) {
            super("context cancelled: " + reason);
        }
    }
}
