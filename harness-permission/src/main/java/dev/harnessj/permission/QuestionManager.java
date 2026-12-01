package dev.harnessj.permission;

import dev.harnessj.ctx.Ctx;
import dev.harnessj.event.EventBus;
import dev.harnessj.event.Events;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 提问挂起-唤醒：与审批同底座（Deferred → CompletableFuture）。[OC question/index.ts]
 */
public final class QuestionManager {

    private final EventBus bus;
    private final Map<String, CompletableFuture<List<String>>> pending = new ConcurrentHashMap<>();

    public QuestionManager(EventBus bus) {
        this.bus = bus;
    }

    public List<String> ask(Ctx ctx, String requestId, String sessionId, String questionsJson, long timeoutMs)
            throws InterruptedException {
        CompletableFuture<List<String>> f = new CompletableFuture<>();
        pending.put(requestId, f);
        ctx.onCancel(() -> f.completeExceptionally(new InterruptedException("cancelled")));
        bus.publish(new Events.QuestionAsked(requestId, sessionId, questionsJson));
        try {
            return f.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException te) {
            throw new InterruptedException("question-timeout");
        } catch (java.util.concurrent.ExecutionException ee) {
            throw new InterruptedException("question-cancelled");
        } finally {
            pending.remove(requestId);
        }
    }

    public void resolve(String requestId, List<String> answers) {
        CompletableFuture<List<String>> f = pending.remove(requestId);
        if (f != null) {
            f.complete(answers);
            bus.publish(new Events.QuestionReplied(requestId, false));
        }
    }

    public void reject(String requestId) {
        CompletableFuture<List<String>> f = pending.remove(requestId);
        if (f != null) {
            f.completeExceptionally(new InterruptedException("rejected"));
            bus.publish(new Events.QuestionReplied(requestId, true));
        }
    }
}
