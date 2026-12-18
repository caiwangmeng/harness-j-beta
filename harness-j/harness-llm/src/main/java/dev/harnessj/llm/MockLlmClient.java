package dev.harnessj.llm;

import dev.harnessj.common.prompts.LlmTexts;
import dev.harnessj.ctx.Ctx;
import dev.harnessj.schema.LlmEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * 脚本化 LLM：按序吐预置事件流，用于引擎单测与 `--mock` 冒烟（无网络/密钥也能跑通 Main Loop）。
 * 每个"轮脚本"是 request→事件序列 的函数，可同时断言收到的请求（tools 是否为 null 即小黑屋）。
 */
public final class MockLlmClient implements LlmClient {

    private final ConcurrentLinkedQueue<Function<Request, List<LlmEvent>>> turns = new ConcurrentLinkedQueue<>();
    private final AtomicReference<Request> lastRequest = new AtomicReference<>();
    private final List<Request> seen = new ArrayList<>();
    private volatile Function<Request, List<LlmEvent>> persistent;

    /**
     * 追加一条固定事件脚本。
     */
    public MockLlmClient then(LlmEvent... events) {
        turns.add(req -> List.of(events));
        return this;
    }

    public MockLlmClient thenFn(Function<Request, List<LlmEvent>> fn) {
        turns.add(fn);
        return this;
    }

    /**
     * 常驻脚本：队列耗尽后每轮调用（动态 mock，如"见到注入标记才收尾"）。
     */
    public MockLlmClient alwaysFn(Function<Request, List<LlmEvent>> fn) {
        this.persistent = fn;
        return this;
    }

    @Override
    public void stream(Ctx ctx, Request req, LlmEventHandler handler) throws LlmException {
        lastRequest.set(req);
        synchronized (seen) {
            seen.add(req);
        }
        ctx.checkCancelled();
        Function<Request, List<LlmEvent>> turn = turns.poll();
        if (turn == null) turn = persistent;
        if (turn == null) {
            // 脚本耗尽：以纯文本收尾，避免死循环。
            handler.onEvent(new LlmEvent.TextStart());
            handler.onEvent(new LlmEvent.TextDelta(LlmTexts.MOCK_SCRIPT_EXHAUSTED));
            handler.onEvent(new LlmEvent.TextEnd());
            handler.onEvent(new LlmEvent.Finish(dev.harnessj.schema.Message.FINISH_STOP, dev.harnessj.schema.Message.Usage.ZERO));
            return;
        }
        for (LlmEvent e : turn.apply(req)) {
            if (ctx.isCancelled()) throw new LlmException.AbortedError(ctx.cancelReason());
            handler.onEvent(e);
        }
    }

    public Request lastRequest() {
        return lastRequest.get();
    }

    public List<Request> requests() {
        synchronized (seen) {
            return List.copyOf(seen);
        }
    }

    public int turnCount() {
        synchronized (seen) {
            return seen.size();
        }
    }
}
