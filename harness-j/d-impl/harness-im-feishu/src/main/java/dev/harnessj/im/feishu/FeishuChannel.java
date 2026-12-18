package dev.harnessj.im.feishu;

import com.lark.oapi.channel.ChannelEventHandler;
import com.lark.oapi.channel.LarkChannel;
import com.lark.oapi.channel.LarkChannelFactory;
import com.lark.oapi.channel.config.LarkChannelOptions;
import com.lark.oapi.channel.model.BotIdentity;
import com.lark.oapi.channel.model.CardActionEvent;
import com.lark.oapi.channel.model.ChannelErrorEvent;
import com.lark.oapi.channel.model.MarkdownStreamController;
import com.lark.oapi.channel.model.NormalizedMessage;
import com.lark.oapi.channel.model.RejectEvent;
import com.lark.oapi.channel.model.SendInput;
import com.lark.oapi.channel.model.SendOptions;
import com.lark.oapi.channel.model.SendResult;
import com.lark.oapi.channel.model.StreamInput;
import dev.harnessj.im.ImChannel;
import dev.harnessj.im.ImConfig;
import dev.harnessj.im.ImHost;
import dev.harnessj.im.ImInbound;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 飞书通道实现（外挂 jar，靠 {@code META-INF/services} 被发现，核心模块不认识本类）。
 *
 * <p><b>SDK 的串行职责刻意关掉</b>（{@code chatQueueEnabled=false}）：同会话单 run 已由 harness-cli
 * 侧的 busy 表保证，两层都排队只会把「注入即生效」拖成「等前一条处理完」。
 * 但<b>去重与过期保留</b>（SDK 默认 12h / 30min）——IM 的重投与陈旧消息是真实存在的，
 * 让 SDK 挡比我们重写一遍便宜。
 *
 * <p><b>代理</b>：本机 JDK 在 macOS 上会自动继承系统代理（实测 https.proxyHost=127.0.0.1:7897，
 * 飞书域名同样被塞进代理），而实测 open.feishu.cn / msg-frontier.feishu.cn 直连都通。
 * 解法是 {@code bin/jvm-opts.sh} 把飞书域名加进 {@code -Dhttp.nonProxyHosts}：只让这些域名直连，
 * 其他域名（LLM 网关等）的代理行为一字不动。
 *
 * <p>这里<b>刻意不去改</b> {@code https.proxyHost} 系统属性：serve 是多会话常驻进程，
 * 飞书发送与 LLM 请求会并发，临时摘属性会把对方的请求一起拽成直连 —— 为了自己通而改全局，
 * 正是「可摘除」这条约束要拦的事。
 */
public final class FeishuChannel implements ImChannel {

    private static final dev.harnessj.log.Log log = dev.harnessj.log.Logs.get(FeishuChannel.class);

    private final ImConfig cfg;
    private volatile LarkChannel channel;
    private volatile BotIdentity identity;
    /** 宿主回调：start 时记住，供 SDK 回调 lambda 使用。 */
    private volatile ImHost host;

    FeishuChannel(ImConfig cfg) {
        this.cfg = cfg;
    }

    @Override
    public String name() {
        return FeishuProvider.NAME;
    }

    @Override
    public void start(ImHost host) throws Exception {
        this.host = host;
        LarkChannelOptions.Builder b = LarkChannelOptions.newBuilder(cfg.appId(), cfg.appSecret())
                .transport(cfg.websocket() ? "websocket" : "webhook")
                .domain(cfg.domain())
                .source("harness-j");

        LarkChannelOptions.PolicyConfig policy = new LarkChannelOptions.PolicyConfig();
        policy.setDmMode(cfg.dmMode());
        policy.setRequireMention(cfg.requireMention());
        policy.setRespondToMentionAll(cfg.respondToMentionAll());
        if (!cfg.dmAllowlist().isEmpty()) policy.setDmAllowlist(cfg.dmAllowlist());
        if (!cfg.groupAllowlist().isEmpty()) policy.setGroupAllowlist(cfg.groupAllowlist());
        b.policy(policy);

        LarkChannelOptions.SafetyConfig safety = new LarkChannelOptions.SafetyConfig();
        // 串行交给宿主（busy 表），SDK 不再排第二层队。
        safety.setChatQueueEnabled(cfg.serializeChat());
        b.safety(safety);

        LarkChannelOptions.OutboundConfig outbound = new LarkChannelOptions.OutboundConfig();
        outbound.setTextChunkLimit(cfg.textChunkChars());
        outbound.setStreamThrottleMs(cfg.streamThrottleMs());
        outbound.setStreamThrottleChars(cfg.streamThrottleChars());
        outbound.setStreamInitialText(cfg.streamInitialText());
        b.outbound(outbound);

        if (!cfg.websocket()) {
            LarkChannelOptions.WebhookOptions wh = new LarkChannelOptions.WebhookOptions();
            wh.setVerificationToken(cfg.verificationToken());
            wh.setEncryptKey(cfg.encryptKey());
            b.webhook(wh);
        }

        LarkChannel c = LarkChannelFactory.createLarkChannel(b.build());

        c.<NormalizedMessage>on("message", ev -> onMessage(c, ev));
        c.<CardActionEvent>on("cardAction", this::onCardAction);
        c.<RejectEvent>on("reject", ev -> log.info("飞书入站被策略拒绝 reason={} chat={} sender={}",
                ev.getReason(), ImInboundUtil.shortId(ev.getChatId()), ImInboundUtil.shortId(ev.getSenderId())));
        c.<ChannelErrorEvent>on("error", ev -> {
            ImHost h = host;
            log.warn("飞书通道事件异常 event={}", ev.getEventName());
            if (h != null) h.onChannelError("event:" + ev.getEventName(), ev.getError());
        });

        this.channel = c;
        try {
            // 握手有超时：拿不到就抛，由装配层降级为 warn —— 不能让它无限挂着拖住 serve 启动。
            this.identity = c.connect().get(45, TimeUnit.SECONDS);
        } catch (Exception e) {
            this.channel = null;
            throw new IllegalStateException("飞书长连接握手失败: " + e, e);
        }
        log.info("飞书通道已连接 bot={} openId={} transport={} chunk={}字符 节流={}ms/{}字",
                identity == null ? "?" : identity.getName(),
                identity == null ? "?" : ImInboundUtil.shortId(identity.getOpenId()),
                cfg.websocket() ? "websocket" : "webhook",
                cfg.textChunkChars(), cfg.streamThrottleMs(), cfg.streamThrottleChars());
    }

    /** 入站消息 → 契约层归一对象 → 宿主。SDK 已按 policy 过滤，这里只做形状转换。 */
    private void onMessage(LarkChannel c, NormalizedMessage m) {
        ImHost h = host;
        if (h == null) return;
        try {
            ImInbound in = new ImInbound(
                    m.getChatId(),
                    "p2p".equalsIgnoreCase(m.getChatType()) ? ImInbound.DM : ImInbound.GROUP,
                    m.getMessageId(),
                    m.getSenderId(),
                    m.getSenderName(),
                    ImInboundUtil.stripMentions(m.getContent(), c == null ? null : botOpenId()),
                    m.isMentionedBot(),
                    m.isMentionAll());
            // 纯资源消息（语音/图片）：SDK 的 content 可能为空，但有 resources → 交给宿主决定怎么提示。
            if (in.payload().isEmpty() && m.getResources() != null && !m.getResources().isEmpty()) {
                in = in.withText(ImInboundUtil.resourcePlaceholder(m));
            }
            h.onMessage(in);
        } catch (Throwable t) {
            // 通道回调线程绝不能把异常抛回 SDK：会打断它的事件循环，后续消息全丢。
            log.error(t, "飞书入站处理失败 chat={}", ImInboundUtil.shortId(m.getChatId()));
        }
    }

    private void onCardAction(CardActionEvent ev) {
        ImHost h = host;
        if (h == null) return;
        try {
            Map<String, String> value = new LinkedHashMap<>();
            if (ev.getActionValue() != null) {
                for (Map.Entry<String, Object> e : ev.getActionValue().entrySet()) {
                    value.put(e.getKey(), e.getValue() == null ? "" : String.valueOf(e.getValue()));
                }
            }
            String action = value.getOrDefault("action", ev.getActionTag() == null ? "" : ev.getActionTag());
            h.onCardAction(ev.getChatId(), ev.getMessageId(), action, value);
        } catch (Throwable t) {
            log.error(t, "飞书卡片动作处理失败 chat={}", ImInboundUtil.shortId(ev.getChatId()));
        }
    }

    @Override
    public boolean isConnected() {
        LarkChannel c = channel;
        try {
            return c != null && c.isConnected();
        } catch (Throwable bad) {
            return false;
        }
    }

    @Override
    public void sendText(String chatId, String text) throws Exception {
        LarkChannel c = require();
        // 分片由 SDK 的 outbound.textChunkLimit 负责，宿主不必自己切。
        c.sendSync(chatId, SendInput.text(text == null ? " " : text));
    }

    @Override
    public String sendCard(String chatId, dev.harnessj.im.ImCard card) throws Exception {
        LarkChannel c = require();
        Map<String, Object> json = FeishuCards.toCard(card);
        SendResult r = c.sendSync(chatId, SendInput.card(json));
        return r == null ? null : r.getMessageId();
    }

    @Override
    public void updateCard(String messageId, dev.harnessj.im.ImCard card) {
        LarkChannel c = channel;
        if (c == null || messageId == null || messageId.isBlank()) return;
        try {
            c.updateCard(messageId, FeishuCards.toCard(card)).get(20, TimeUnit.SECONDS);
        } catch (Throwable bad) {
            // 刷状态失败不该冒泡：审批/回答本身已经生效，卡片停在旧样子只是不好看。
            log.debug("飞书卡片更新失败 mid={} err={}", ImInboundUtil.shortId(messageId), bad.getMessage());
        }
    }

    @Override
    public ImReply openReply(String chatId) throws Exception {
        LarkChannel c = require();
        // SDK 的 stream() 需要一个 produce 回调，它在线程里通过 controller 往里写。
        // 我们要的是"宿主随时 append"的推模型，所以用 SynchronousQueue 把 produce 阻塞住，
        // 内容由 StreamReply 逐步喂给 controller —— 避免我们自己起线程轮询。
        StreamReply reply = new StreamReply(c, chatId, cfg);
        reply.begin();
        return reply;
    }

    @Override
    public String botOpenId() {
        BotIdentity i = identity;
        if (i != null && i.getOpenId() != null) return i.getOpenId();
        LarkChannel c = channel;
        try {
            BotIdentity live = c == null ? null : c.getBotIdentity();
            return live == null ? null : live.getOpenId();
        } catch (Throwable bad) {
            return null;
        }
    }

    @Override
    public void close() {
        LarkChannel c = channel;
        channel = null;
        host = null;
        if (c != null) {
            try {
                c.disconnect().get(10, TimeUnit.SECONDS);
            } catch (Throwable bad) {
                log.debug("飞书断开异常（忽略）: {}", bad.getMessage());
            }
        }
    }

    private LarkChannel require() {
        LarkChannel c = channel;
        if (c == null) throw new IllegalStateException("飞书通道未启动");
        return c;
    }

}
