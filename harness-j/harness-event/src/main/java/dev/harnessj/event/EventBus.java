package dev.harnessj.event;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * 进程内事件总线（PubSub）。[JC F-04 → OC event.ts 简化版][详细设计 §7.3]
 *
 * <p>引擎只在生命周期节点发布事件；TerminalReporter、飞书 Bot、SSE 端、审批 UI 均为订阅者——
 * 输出与引擎解耦（F-04 的终态）。虚拟线程上派发，订阅者异常隔离不影响主循环。
 */
public final class EventBus {

    private static final dev.harnessj.log.Log log = dev.harnessj.log.Logs.get(EventBus.class);

    private final Map<Class<?>, List<Consumer<Object>>> subs = new ConcurrentHashMap<>();
    private final List<Consumer<Event>> wildcard = new CopyOnWriteArrayList<>();

    private static void safe(Runnable r) {
        try {
            r.run();
        } catch (Throwable t) {
            log.error(t, "订阅者异常（已忽略，不影响主流程）");
        }
    }

    @SuppressWarnings("unchecked")
    public <E extends Event> void subscribe(Class<E> type, Consumer<E> handler) {
        subs.computeIfAbsent(type, k -> new CopyOnWriteArrayList<>()).add((Consumer<Object>) (Consumer<?>) handler);
    }

    /**
     * 订阅所有事件（TerminalReporter 用）。
     */
    public void subscribeAll(Consumer<Event> handler) {
        wildcard.add(handler);
    }

    public void publish(Event e) {
        List<Consumer<Object>> list = subs.get(e.getClass());
        if (list != null) {
            for (Consumer<Object> h : list) {
                safe(() -> h.accept(e));
            }
        }
        for (Consumer<Event> h : wildcard) {
            safe(() -> h.accept(e));
        }
    }

    /**
     * 所有 harness 事件的标记接口。
     */
    public interface Event {
    }
}
