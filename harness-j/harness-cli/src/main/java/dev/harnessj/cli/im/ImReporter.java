package dev.harnessj.cli.im;

import dev.harnessj.common.WebDefaults;
import dev.harnessj.event.EventBus;
import dev.harnessj.event.Events;
import dev.harnessj.im.ImCard;
import dev.harnessj.im.ImChannel;
import dev.harnessj.im.ImDefaults;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * IM 侧 Reporter：订阅引擎事件流，把"跑任务"这件事呈现到聊天窗口。
 *
 * <p>与 {@code TerminalReporter} 平级——两者都是 {@link EventBus} 的订阅者，引擎对输出无知。
 * 所以接入飞书<b>不需要改引擎一行代码</b>，这正是事件总线当初解耦的目的。
 *
 * <p>推什么、不推什么，口径来自设计文档 §2.4「人类视图缩略、模型视图全量」：
 * <ul>
 *   <li>推：审批/提问（要人动手）、运行级异常、最终回答（流式 + 一轮汇总）；</li>
 *   <li>不推：思考过程、成功的工具调用原文、<b>单次工具失败的独立卡片</b>（{@code push_tool_error}
 *       默认 false）、上下文水位——这些是排障材料，属于页面/日志的职责，
 *       发到群里只会把真正要看的审批挤下去。</li>
 * </ul>
 *
 * <p><b>只服务 IM 发起过的会话</b>：事件带 sessionId，本类经 chatOf 反查 chatId；查不到就静默跳过。
 * 否则会出现"在网页上跑任务，结果飞书群里莫名收到推送"（人没订阅过，这是骚扰，也泄露内容）。
 */
public final class ImReporter {

    private static final dev.harnessj.log.Log log = dev.harnessj.log.Logs.get(ImReporter.class);

    private final EventBus bus;
    private final ImBridge bridge;

    /** sessionId → 本轮的流式句柄（TextDelta 往里写，RunDone 收尾）。 */
    private final Map<String, ImChannel.ImReply> turns = new ConcurrentHashMap<>();
    /** sessionId → 本轮累计文本（没有流式能力时的兜底，以及定稿口径）。 */
    private final Map<String, StringBuilder> buffers = new ConcurrentHashMap<>();

    public ImReporter(EventBus bus, ImBridge bridge) {
        this.bus = bus;
        this.bridge = bridge;
    }

    public void attach() {
        bus.subscribe(Events.TextDelta.class, this::onText);
        bus.subscribe(Events.RunDone.class, this::onRunDone);
        bus.subscribe(Events.ToolCallDone.class, this::onToolDone);
        bus.subscribe(Events.PermissionAsked.class, bridge::onPermissionAsked);
        bus.subscribe(Events.QuestionAsked.class, bridge::onQuestionAsked);
        bus.subscribe(Events.PermissionResolved.class, bridge::onPermissionResolved);
        bus.subscribe(Events.QuestionReplied.class, bridge::onQuestionReplied);
        bus.subscribe(Events.ErrorOccurred.class, this::onError);
        log.info("IM Reporter 已挂载（审批/提问/运行异常/最终回答会推送到已绑定的会话；单次工具失败默认不推，"
                + "如需恢复请配 {}=true）", ImDefaults.KEY_PUSH_TOOL_ERROR);
    }

    // ---------- 流式输出 ----------

    private void onText(Events.TextDelta e) {
        String sid = e.sessionId();
        if (sid == null || !bridge.bound(sid)) return;
        String chatId = bridge.chatOf(sid);
        if (chatId == null) return;
        buffers.computeIfAbsent(sid, k -> new StringBuilder()).append(e.text() == null ? "" : e.text());
        // 一轮只在第一条增量时开句柄：避免每个 delta 都发一条消息（飞书会限流，群里也是刷屏）。
        ImChannel.ImReply r = turns.get(sid);
        if (r == null) {
            r = bridge.openReply(chatId);
            if (r == null) return;
            turns.put(sid, r);
        }
        r.append(e.text());
    }

    private void onRunDone(Events.RunDone e) {
        String sid = e.sessionId();
        StringBuilder buf = buffers.remove(sid);
        ImChannel.ImReply r = turns.remove(sid);
        if (sid == null || !bridge.bound(sid)) {
            if (r != null) close(r, buf);
            return;
        }
        String summary = summary(e);
        if (r != null) {
            // 定稿用引擎给出的最终文本（若可得），否则退回累计增量；再补一行耗时/花费汇总。
            String finalText = buf == null || buf.length() == 0 ? null : buf.toString();
            try {
                r.finish(joinNonBlank(finalText, summary));
            } catch (Throwable bad) {
                log.debug("IM 流式收尾失败 sid={}: {}", sid, bad.getMessage());
            }
            turns.remove(sid);
        } else if (buf != null && buf.length() > 0) {
            bridge.sendMarkdown(sid, summary);   // 有正文时汇总单独一条，别把答案吞了
        } else if (bridge.verbose()) {
            bridge.sendMarkdown(sid, summary);
        }
    }

    private void close(ImChannel.ImReply r, StringBuilder buf) {
        try {
            r.finish(buf == null ? null : buf.toString());
        } catch (Throwable ignored) {
            r.close();
        }
    }

    /** 一轮汇总：stopReason 决定颜色语义，成本与轮数是人最关心的两个数。 */
    private String summary(Events.RunDone e) {
        String sr = e.stopReason() == null ? "?" : e.stopReason();
        boolean bad = sr.contains("error") || sr.contains("abort") || sr.contains("overflow");
        return (bad ? "⚠️ 本轮结束：" : "✅ 本轮完成 ")
                + "· " + e.turns() + " 轮"
                + (e.totalCost() > 0 ? " · $" + String.format(java.util.Locale.ROOT, "%.4f", e.totalCost()) : "")
                + " · " + sr
                + (e.traceFile() == null || e.traceFile().isBlank() ? "" : " · trace 已存");
    }

    /**
     * 工具失败卡片：默认<b>不推</b>（{@code push_tool_error=false}），失败细节仍进 trace/Web 端与模型上下文。
     *
     * <p>关掉的原因是刷屏：探索型任务里模型多半会自己重试掉单次报错（路径没猜对、命令缺参数），
     * 而 IM 通道是"人看"的视图，逐条 danger 卡片会把真正要动手的审批/提问顶出屏幕。
     * 真出大事时仍有一条兜底：{@link #summary} 在 stopReason 含 error/abort/overflow 时会打 ⚠️，
     * 运行级异常另有 {@link #onError} 单独推卡片。要恢复旧行为就在飞书配置里写 {@code push_tool_error: true}。
     */
    private void onToolDone(Events.ToolCallDone e) {
        if (!e.isError() || e.sessionId() == null || !bridge.bound(e.sessionId())) return;
        if (!bridge.config().pushToolError()) {
            log.debug("IM 已按 push_tool_error=false 略过工具失败推送 sid={} tool={}", e.sessionId(), e.name());
            return;
        }
        String out = e.outputPreview() == null ? "" : ImView.oneLine(e.outputPreview(), 240);
        bridge.sendCard(e.sessionId(), ImCard.of("工具执行失败")
                .template(ImCard.T_DANGER)
                .kv("工具", e.name())
                .code(out.isEmpty() ? "(无输出)" : out)
                .footer("会话 " + e.sessionId())
                .build());
    }

    private void onError(Events.ErrorOccurred e) {
        if (e.sessionId() == null || !bridge.bound(e.sessionId())) return;
        bridge.sendCard(e.sessionId(), ImCard.of("运行异常")
                .template(ImCard.T_DANGER)
                .kv("位置", e.where())
                .text(ImView.cut(e.message(), WebDefaults.DEF_HISTORY_MAX_CHARS))
                .footer("会话 " + e.sessionId())
                .build());
    }

    /** 会话被停止/重置时丢掉半截流式句柄，免得下一条消息写进已结束的卡片。 */
    public void forget(String sessionId) {
        ImChannel.ImReply r = turns.remove(sessionId);
        buffers.remove(sessionId);
        if (r != null) {
            try {
                r.fail("本轮已结束");
            } catch (Throwable ignored) {
                r.close();
            }
        }
    }

    private static String joinNonBlank(String a, String b) {
        if (a == null || a.isBlank()) return b;
        if (b == null || b.isBlank()) return a;
        return a.stripTrailing() + "\n\n---\n" + b;
    }
}
