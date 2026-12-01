package dev.harnessj.ctx;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 极简树状 Span（百行内零依赖）。挂在 Ctx 的 {@link Ctx#SPAN_KEY} 上自动级联父子。
 * [JC F-20][详细设计 §7.2] 正式 Tracing 归 observability 层，这里只提供挂载载体。
 */
public final class Span {

    private final String name;
    private final long startNanos = System.nanoTime();
    private final Map<String, Object> attributes = new ConcurrentHashMap<>();
    private final List<Span> children = new CopyOnWriteArrayList<>();
    private volatile long durationNanos = -1;

    public Span(String name) {
        this.name = name;
    }

    /**
     * 在 parent 下开子 Span 并绑定到返回的 Ctx。
     */
    public static Ctx start(Ctx parent, String name) {
        Span span = new Span(name);
        Object p = parent.get(Ctx.SPAN_KEY);
        if (p instanceof Span ps) ps.children.add(span);
        return parent.withAttribute(Ctx.SPAN_KEY, span);
    }

    public void attribute(String k, Object v) {
        if (v != null) attributes.put(k, v);
    }

    public void end() {
        durationNanos = System.nanoTime() - startNanos;
    }

    public String name() {
        return name;
    }

    public long durationMillis() {
        return durationNanos < 0 ? -1 : durationNanos / 1_000_000L;
    }

    public Map<String, Object> attributes() {
        return Map.copyOf(attributes);
    }

    public List<Span> children() {
        return List.copyOf(children);
    }
}
