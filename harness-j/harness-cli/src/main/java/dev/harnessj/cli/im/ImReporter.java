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
 *   <li>推：审批/提问（要人动手）、运行级异常、<b>一轮结束时的最终结论</b>（正文 + 耗时/花费汇总）；</li>
 *   <li>不推：思考过程、成功的工具调用原文、<b>生成过程的逐段刷新</b>（{@code push_stream} 默认 false）、
 *       <b>单次工具失败的独立卡片</b>（{@code push_tool_error} 默认 false）、上下文水位——
 *       这些是排障材料，属于页面/日志的职责，发到群里只会把真正要看的审批挤下去。</li>
 * </ul>
 *
 * <p><b>默认形态：过程静默、结论必达</b>。{@code push_stream=false} 时 {@link #onText} 只把增量
 * 攒进 {@link #buffers}、不开流式句柄（连「已收到，正在处理…」占位卡片都不发），到
 * {@link #onRunDone} 一次性推一条完整结论。代价是发完消息到出结论之间聊天窗口毫无动静，
 * 长任务可能静默数分钟——这是明确选的取舍（过程刷屏比等待更烦）；判断是否卡住请看日志或 Web 控制台。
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
        log.info("IM Reporter 已挂载：审批/提问/运行异常照常推；本轮结论{}；单次工具失败{}",
                bridge.config().pushStream()
                        ? "以流式逐段刷新（" + ImDefaults.KEY_PUSH_STREAM + "=true）"
                        : "在结束时一次性推送、生成过程不推（配 " + ImDefaults.KEY_PUSH_STREAM + "=true 可恢复流式）",
                bridge.config().pushToolError() ? "也会单独推一条卡片" : "默认不推");
    }

    // ---------- 流式输出 ----------

    private void onText(Events.TextDelta e) {
        String sid = e.sessionId();
        if (sid == null || !bridge.bound(sid)) return;
        String chatId = bridge.chatOf(sid);
        if (chatId == null) return;
        buffers.computeIfAbsent(sid, k -> new StringBuilder()).append(e.text() == null ? "" : e.text());
        // 非流式：只攒文本，不开句柄也不 append —— 本轮一条消息都不会进聊天窗口，
        // 由 RunDone 一次性推完整结论（含"已收到，正在处理…"占位卡片也不出现）。
        if (!bridge.config().pushStream()) return;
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
        String text = buf == null || buf.length() == 0 ? null : buf.toString();
        if (r != null) {
            // 流式定稿：用累计增量（若可得）补一行耗时/花费汇总，原地改写那条卡片。
            try {
                r.finish(joinNonBlank(text, summary));
            } catch (Throwable bad) {
                log.debug("IM 流式收尾失败 sid={}: {}", sid, bad.getMessage());
            }
        } else {
            // 没有句柄的两种情形都走这里：① 非流式（默认）；② 开了流式但句柄没建起来
            //（通道异常）。必须保证"一定有一条消息"——模型没吐正文时退推汇总，
            // 否则表现为"在飞书发了话，半天毫无反应"。
            bridge.sendMarkdown(sid, text == null ? summary : joinNonBlank(text, summary));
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
        // 截断收口必须进 bad：它是"话没说完就停了"，正是用户在飞书侧感知最强、
        // 却最容易与"答完了"混淆的一种（历史上它一路记 natural，只能靠人肉比对冒号）。
        // truncated 只打 ⚠️ 不当 ✕ —— 引擎已尽力补发过，不算运行故障。
        boolean truncated = sr.startsWith("truncated");
        // 「N 步」= 这次 run 里发生了几次真实 LLM 调用（Events.RunDone.turns，同样是步数口径），
        // 不是"跑了 N 轮问答"——一次提问就能烧掉几十步。写「轮」会让人以为自己在多轮拉锯。
        return (bad ? "⚠️ 本轮结束：" : truncated ? "⚠️ 本轮未写完：" : "✅ 本轮完成 ")
                + "· " + e.turns() + " 步"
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

    private static String joinNonBlank(String a, String b) {
        if (a == null || a.isBlank()) return b;
        if (b == null || b.isBlank()) return a;
        return a.stripTrailing() + "\n\n---\n" + b;
    }
}
