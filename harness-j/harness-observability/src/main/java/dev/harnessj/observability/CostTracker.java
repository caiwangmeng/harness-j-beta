package dev.harnessj.observability;

import dev.harnessj.ctx.Ctx;
import dev.harnessj.ctx.Span;
import dev.harnessj.llm.LlmClient;
import dev.harnessj.llm.LlmException;
import dev.harnessj.schema.LlmEvent;
import dev.harnessj.schema.Message;
import dev.harnessj.store.SessionStore;

/**
 * CostTracker：实现 LlmClient 的装饰器，零侵入包裹真实 Provider。[JC F-19][OC projector.applyUsage]
 *
 * <p>装 Provider 层而非 Loop 内 → Subagent 的调用也自动被监控。
 * 约定：Request.options.user 携带 sessionId（引擎装配时注入）。
 */
public final class CostTracker implements LlmClient {

    private final LlmClient delegate;
    private final SessionStore store;

    public CostTracker(LlmClient delegate, SessionStore store) {
        this.delegate = delegate;
        this.store = store;
    }

    @Override
    public void stream(Ctx ctx, Request req, LlmEventHandler handler) throws LlmException {
        Ctx spanCtx = Span.start(ctx, "LLM." + (req.toolless() ? "Thinking" : "Action"));
        long t0 = System.nanoTime();
        Message.Usage[] seen = {null};
        delegate.stream(spanCtx, req, event -> {
            if (event instanceof LlmEvent.Finish f) seen[0] = f.usage();
            handler.onEvent(event);
        });
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        if (seen[0] != null) {
            Message.Usage u = seen[0];
            long out = u.output() + u.reasoning();
            double cost = Pricing.cost(req.model(), u.input(), u.cacheRead(), out);
            String sessionId = req.options() != null && req.options().user() != null ? req.options().user() : null;
            if (sessionId != null) {
                // 四档分列入库，不做任何相加：input=未缓存输入，缓存读/写各自成列。
                store.addUsage(sessionId, cost, u.input(), u.cacheRead(), u.cacheWrite(), out);
                store.appendEvent(sessionId, "usage",
                        "{\"model\":\"" + req.model() + "\",\"input\":" + u.input()
                                + ",\"cacheRead\":" + u.cacheRead() + ",\"cacheWrite\":" + u.cacheWrite()
                                + ",\"output\":" + u.output() + ",\"reasoning\":" + u.reasoning()
                                + ",\"cost\":" + cost + ",\"ms\":" + ms + "}");
            }
        }
        Span s = spanCtx.get(Ctx.SPAN_KEY, Span.class);
        if (s != null) {
            s.attribute("latency_ms", ms);
            s.attribute("usage", seen[0] == null ? "n/a" : seen[0].toString());
            s.end();
        }
    }
}
