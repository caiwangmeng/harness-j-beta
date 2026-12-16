package dev.harnessj.permission;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.harnessj.ctx.Ctx;
import dev.harnessj.event.EventBus;
import dev.harnessj.event.Events;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 提问挂起-唤醒：与审批同底座（Deferred → CompletableFuture）。[OC question/index.ts]
 *
 * <p><b>必须收齐全部问题才唤醒</b>：question 一次可携带 N 个问题，但前端/CLI 是分多次提交答案的
 * （点一题算一题）。旧实现 {@code resolve} 一次就 complete，于是用户刚答完第 1 题，引擎立刻拿着
 * {@code [答1]} 继续跑，剩余 N-1 题在模型侧全变成 "(无回答)"——正是"页面没等用户答完就开始"的成因。
 * 现在按 requestId 累加答案，攒够 {@code count()} 才 complete；没攒够只回"已记录第 k 题"。
 *
 * <p><b>可重放</b>：与 {@link ApprovalManager} 同理，SSE 按会话过滤且每 5 分钟主动断流，
 * 错过 QuestionAsked 就只能干等超时（实测 120s 一到整轮作废）。故挂起态保留原始
 * questionsJson 与作答进度，入口层可用 {@link #snapshot(String)} 重建卡片；
 * 超时/取消也补发 {@link Events.QuestionReplied}，绝不留"待选择"的僵尸按钮。
 */
public final class QuestionManager {

    private static final ObjectMapper M = new ObjectMapper();

    private final EventBus bus;
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();

    public QuestionManager(EventBus bus) {
        this.bus = bus;
    }

    /**
     * 阻塞等待人类把<b>全部</b>问题答完；被拒/超时/取消抛 InterruptedException。
     *
     * @param questionsJson question 工具的 questions 参数原文（JSON 数组），其长度即必答数
     */
    public List<String> ask(Ctx ctx, String requestId, String sessionId, String questionsJson, long timeoutMs)
            throws InterruptedException {
        CompletableFuture<List<String>> f = new CompletableFuture<>();
        long askedAt = System.currentTimeMillis();
        Pending p = new Pending(sessionId, questionsJson, count(questionsJson), askedAt,
                askedAt + Math.max(0L, timeoutMs), f);
        pending.put(requestId, p);
        ctx.onCancel(() -> reject(requestId));
        bus.publish(new Events.QuestionAsked(requestId, sessionId, questionsJson, askedAt, p.deadlineAt()));
        try {
            return f.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException te) {
            // 用 remove 的返回值抢"由谁收尾"：可能同一瞬间 resolve 刚收齐并 complete，
            // 无条件再发事件就会出现「已答完」与「超时」两条 QuestionReplied。
            Pending lost = pending.remove(requestId);
            if (lost == null) {
                // 别人已摘走挂起态：只等极短一瞬拿结果，绝不无限 park（防未来新增的
                // "remove 但不 complete"路径把引擎线程吊死）
                try {
                    return f.get(2, TimeUnit.SECONDS);
                } catch (Exception done) {
                    throw new InterruptedException("question-cancelled");
                }
            }
            bus.publish(new Events.QuestionReplied(requestId, sessionId, true, "timeout"));
            // 人已答了几题却卡在最后一题：把已答的回灌出去（未答的由工具层标 "(无回答)"），
            // 比整轮作废划算得多——与审批的 continueOnDeny 同一取向。
            List<String> got = lost.snapshotAnswers();
            if (got.stream().anyMatch(s -> s != null && !s.isBlank())) return got;
            throw new InterruptedException("question-timeout");
        } catch (java.util.concurrent.ExecutionException ee) {
            // reject() 已发过事件，这里不重复
            throw new InterruptedException("question-cancelled");
        } finally {
            pending.remove(requestId);
        }
    }

    /**
     * 提交作答。一次可以只答其中几题（前端逐题点选、CLI 逐条 {@code /answer}），
     * 攒满 total 才唤醒引擎线程——这就是"等用户全部回答完毕才开始"的落点。
     *
     * @param answers 按问题下标对齐的答案；给不满 total 时按下标补齐、空串视为未答
     * @return true = 已收齐并唤醒；false = 仅记录（还差 {@link #remaining(String)} 题）或该提问已终结
     */
    public boolean resolve(String requestId, List<String> answers) {
        Pending p = pending.get(requestId);
        if (p == null || answers == null) return false;
        List<String> merged = p.answers();
        synchronized (merged) {
            // 约定：answers 按题序对齐，只覆盖非空项——半途提交（只答了前两题）不会抹掉已记录的
            for (int i = 0; i < Math.min(answers.size(), merged.size()); i++) {
                String v = answers.get(i);
                if (v != null && !v.isBlank()) merged.set(i, v);
            }
        }
        return settle(requestId, p);
    }

    /**
     * 顺序补位作答（CLI 友好）：把一条答案填进<b>第一个未答</b>槽位，不必关心题号。
     *
     * @return true = 已收齐并唤醒
     */
    public boolean answerNext(String requestId, String answer) {
        Pending p = pending.get(requestId);
        if (p == null) return false;
        List<String> merged = p.answers();
        synchronized (merged) {
            for (int i = 0; i < merged.size(); i++) {
                String cur = merged.get(i);
                if (cur == null || cur.isBlank()) {
                    merged.set(i, answer == null ? "" : answer);
                    break;
                }
            }
        }
        return settle(requestId, p);
    }

    /** 记进度 → 收齐就唤醒；没收齐只发 QuestionProgress 让前端提示"还差几题"。 */
    private boolean settle(String requestId, Pending p) {
        // answers 是普通 ArrayList，跨线程读写必须在同一把锁里完成（写入方是 HTTP 线程，
        // 读取方可能是另一个 HTTP 线程或超时线程），否则计数会读到陈旧值。
        int got;
        synchronized (p.answers()) {
            got = answeredCount(p.answers(), p.total());
        }
        if (got >= p.total()) return finish(requestId, false, "answered");
        if (got > p.partial()) {
            p.setPartial(got);
            bus.publish(new Events.QuestionProgress(requestId, p.sessionId(), got, p.total()));
        }
        return false;
    }

    /**
     * 一次性收齐并唤醒（老入口/脚本化提交用）：答案条数不足会补空串，交由工具层标 "(无回答)"。
     */
    public void answerAll(String requestId, List<String> answers) {
        Pending p = pending.remove(requestId);
        if (p == null) return;
        List<String> out = new ArrayList<>(answers == null ? List.of() : answers);
        while (out.size() < p.total()) out.add("");
        p.future().complete(List.copyOf(out));
        bus.publish(new Events.QuestionReplied(requestId, p.sessionId(), false, "answered"));
    }

    /**
     * 拒绝/取消：唤醒等待线程抛 InterruptedException，并让前端卡片落终态。
     */
    public void reject(String requestId) {
        Pending p = pending.get(requestId);
        if (p == null) return;
        finish(requestId, true, "rejected");
    }

    /** 摘除挂起态并唤醒（或异常结束）。已不在表中则幂等静默（超时线程已抢先处理）。 */
    private boolean finish(String requestId, boolean rejected, String mode) {
        Pending p = pending.remove(requestId);
        if (p == null) return false;
        List<String> answers;
        synchronized (p.answers()) {
            answers = List.copyOf(p.answers());
        }
        if (rejected) {
            p.future().completeExceptionally(new InterruptedException("rejected"));
        } else {
            p.future().complete(answers);
        }
        bus.publish(new Events.QuestionReplied(requestId, p.sessionId(), rejected, mode));
        return true;
    }

    /** 已答的非空答案条数。 */
    private static int answeredCount(List<String> answers, int total) {
        int n = 0;
        int cap = Math.min(answers.size(), total);
        for (int i = 0; i < cap; i++) {
            if (answers.get(i) != null && !answers.get(i).isBlank()) n++;
        }
        return n;
    }

    /** 还差几题没答（入口层回给页面做"请继续作答 2/3"的提示）。 */
    public int remaining(String requestId) {
        Pending p = pending.get(requestId);
        if (p == null) return 0;
        List<String> a = p.answers();
        int got;
        synchronized (a) {
            got = answeredCount(a, p.total());
        }
        return Math.max(0, p.total() - got);
    }

    /**
     * 一条挂起中的提问（入口层 /api/pending 的返回单元，前端据此重建卡片与作答进度）。
     *
     * @param questionsJson 原始 questions JSON，重建卡片必需
     * @param answers       已记录的答案（按题序，未答为空串）——重放时回填勾选，避免用户重复作答
     * @param askedAt       发起时刻（epoch ms）
     * @param deadlineAt    收不齐就判超时的时刻（epoch ms）；0 = 无截止
     */
    public record PendingQuestion(String requestId, String sessionId, String questionsJson, List<String> answers,
                                 int answered, int total, long askedAt, long deadlineAt) {
    }

    /**
     * 某会话当前挂起的提问数（入口层算"在等你"角标用）。
     */
    public int pendingCount(String sessionId) {
        return snapshot(sessionId).size();
    }

    /**
     * 按会话聚合的挂起提问数（一次遍历得出）。与 {@link ApprovalManager#counts()} 同理：
     * 不做逐会话 pendingCount——侧栏轮询 5 秒一次，全表扫 N 遍会成为热点。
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
     * 某会话当前挂起的提问。
     *
     * <p>按 sessionId <b>精确</b>匹配即可：子智能体（{@code sub-*}）的只读沙箱里没有 question
     * 工具（{@code AgentEngine.subRegistry} 只注册 read/glob/grep/bash/web_fetch），所以提问只可能
     * 挂在用户会话上，不存在"子会话在等人答题、父会话角标不亮"的漏标。挂起<b>审批</b>不同，
     * 子会话的 bash 也能触发，那边另有归因问题（见 ServeCommand 的 /api/waiting 注释）。
     *
     * @param sessionId null/空 = 返回全部会话
     */
    public List<PendingQuestion> snapshot(String sessionId) {
        List<PendingQuestion> out = new ArrayList<>();
        for (Map.Entry<String, Pending> en : pending.entrySet()) {
            Pending p = en.getValue();
            if (sessionId == null || sessionId.isBlank() || sessionId.equals(p.sessionId())) {
                out.add(new PendingQuestion(en.getKey(), p.sessionId(), p.questionsJson(),
                        p.snapshotAnswers(), p.partial(), p.total(), p.askedAt(), p.deadlineAt()));
            }
        }
        out.sort((a, b) -> Long.compare(a.askedAt(), b.askedAt()));
        return out;
    }

    /** 某条挂起提问归属的会话 id（入口层越权校验用）；已终结或不存在返回 null。 */
    public String owner(String requestId) {
        Pending p = pending.get(requestId);
        return p == null ? null : p.sessionId();
    }

    /**
     * 按会话批量清理挂起提问（/api/stop、任务取消）。不停掉的话等待线程会一直挂着，
     * 直到超时才醒——表现为"点了停止但任务还在跑"。
     */
    public int cancelSession(String sessionId, String why) {
        if (sessionId == null) return 0;
        int n = 0;
        for (Map.Entry<String, Pending> en : pending.entrySet()) {
            if (sessionId.equals(en.getValue().sessionId()) && finish(en.getKey(), true, "cancelled")) n++;
        }
        return n;
    }

    /**
     * 问题条数 = 数组长度。这里<b>必须</b>与 QuestionTool 回灌时的下标口径完全一致（它按
     * {@code questions.get(i)} 逐题拼 "问题 = 答案"），所以不能过滤掉"题干为空的项"——
     * 一旦少算，答案下标就会与问题错位，模型看到的问答对不上。
     * 解析失败/空数组按 1 题处理：宁多勿少，少了会把半截答案当"已答完"提前放行。
     */
    static int count(String questionsJson) {
        if (questionsJson == null || questionsJson.isBlank()) return 1;
        try {
            JsonNode n = M.readTree(questionsJson);
            if (n.isArray()) return Math.max(1, n.size());
            if (n.isObject() && n.path("questions").isArray()) return Math.max(1, n.get("questions").size());
        } catch (Exception bad) {
            // 非法 JSON 不致命：退化成单题，用户提交一次即放行
        }
        return 1;
    }

    /** 挂起态：答案槽位数=total，逐题覆写；partial 记已收条数（事件里回给前端做进度）。 */
    private static final class Pending {
        private final String sessionId;
        private final String questionsJson;
        private final int total;
        private final long askedAt;
        private final long deadlineAt;
        private final CompletableFuture<List<String>> future;
        private final List<String> answers;
        private volatile int partial;

        Pending(String sessionId, String questionsJson, int total, long askedAt, long deadlineAt,
                CompletableFuture<List<String>> future) {
            this.sessionId = sessionId;
            this.questionsJson = questionsJson;
            this.total = Math.max(1, total);
            this.askedAt = askedAt;
            this.deadlineAt = deadlineAt;
            this.future = future;
            this.answers = new ArrayList<>(java.util.Collections.nCopies(this.total, ""));
        }

        String sessionId() {
            return sessionId;
        }

        String questionsJson() {
            return questionsJson;
        }

        int total() {
            return total;
        }

        long askedAt() {
            return askedAt;
        }

        long deadlineAt() {
            return deadlineAt;
        }

        List<String> answers() {
            return answers;
        }

        /** 加锁快照当前已记录的答案（超时兜底回灌用）。 */
        List<String> snapshotAnswers() {
            synchronized (answers) {
                return List.copyOf(answers);
            }
        }

        int partial() {
            return partial;
        }

        void setPartial(int v) {
            this.partial = v;
        }

        CompletableFuture<List<String>> future() {
            return future;
        }
    }
}
