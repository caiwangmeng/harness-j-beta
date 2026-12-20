package dev.harnessj.im.feishu;

import com.lark.oapi.channel.ChannelEventHandler;
import com.lark.oapi.channel.LarkChannel;
import com.lark.oapi.channel.LarkChannelFactory;
import com.lark.oapi.channel.config.LarkChannelOptions;
import com.lark.oapi.channel.model.BotIdentity;
import com.lark.oapi.channel.model.CardActionEvent;
import com.lark.oapi.channel.model.ChannelErrorEvent;
import com.lark.oapi.channel.model.NormalizedMessage;
import com.lark.oapi.channel.model.RejectEvent;
import com.lark.oapi.channel.model.SendInput;
import com.lark.oapi.channel.model.SendResult;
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
    /**
     * 最后一次<b>任何</b>入站事件的毫秒时间戳（0=本次启动以来从没收到），供看门狗判活性。
     *
     * <p>打点刻意放在各 handler 的<b>第一行</b>，且在 reject 上也打：
     * 被策略拒绝的消息同样是"飞书把事件送到我们手上"的铁证。少记这一条，
     * 白名单挡了人会被误判成连接假死——这正是本次要修的那类误报。
     */
    private final java.util.concurrent.atomic.AtomicLong lastInboundAt = new java.util.concurrent.atomic.AtomicLong(0L);
    /** 入站事件累计条数（分消息/菜单/卡片/拒绝，用于区分"完全没事件"与"只有事件没回复"）。 */
    private final java.util.concurrent.atomic.AtomicLong inboundCount = new java.util.concurrent.atomic.AtomicLong(0L);
    /**
     * 已确认为<b>单聊</b>的 chat_id（从入站消息的 chatType 学到，容量封顶防常驻进程长胖）。
     *
     * <p>卡片回调事件体里没有 chatType，实现层无法自己判断这条 chat 是群还是单聊。
     * 菜单点击只应回到单聊，所以由 cardAction 补学的 open→chat 映射必须过这张表筛一道；
     * 否则群里点一下卡片按钮，下一次菜单点击就会把本该私发的内容打进那个群。
     */
    private final Map<String, Boolean> dmChats = java.util.Collections.synchronizedMap(
            new java.util.LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> e) {
                    return size() > DM_CHATS_MAX;
                }
            });

    private static final int DM_CHATS_MAX = 200;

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

        // 菜单事件必须在 connect 之前挂上：dispatcher 建连后即开始投递，晚挂会丢掉首批点击
        //（表现同"审批卡片有时收不到"——只有真机联调才复现的静默失效）。
        if (cfg.menuEnabled()) {
            boolean hooked = FeishuMenuHook.attach(c, this::onMenuEvent);
            if (!hooked) log.warn("飞书自定义菜单未生效（详见 FeishuMenuHook）：菜单按钮点了不会有任何反应");
        }

        c.<NormalizedMessage>on("message", ev -> onMessage(c, ev));
        c.<CardActionEvent>on("cardAction", this::onCardAction);
        // reject 也要 markInbound：被策略挡掉的消息同样是"飞书把事件送到了我们手上"的证据。
        // 漏了这一条，dm_allowlist 挡住别人就会被看门狗误判成连接假死。
        c.<RejectEvent>on("reject", ev -> {
            markInbound("reject");
            log.info("飞书入站被策略拒绝 reason={} chat={} sender={}",
                    ev.getReason(), ImInboundUtil.shortId(ev.getChatId()), ImInboundUtil.shortId(ev.getSenderId()));
        });
        c.<ChannelErrorEvent>on("error", ev -> {
            markInbound("error");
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
        markInbound("message");
        ImHost h = host;
        if (h == null) return;
        try {
            String raw = ImInboundUtil.stripMentions(m.getContent());
            // 语音/图片/文件在飞书里是 content 里的占位标签（<audio key="…"/>），不是用户说的话。
            // 纯资源 → 归零，走宿主的"看不懂这条消息"分支；绝不能填成 "[audio] xxx.mp3"
            // 之类的非空占位——那也是有效载荷，同样会被当指令起一轮（实测白烧一轮 token）。
            // 混排（人还写了话）→ 只剥标签保留文字，照常执行。
            String text = ImInboundUtil.placeholderOnly(raw) ? "" : ImInboundUtil.stripResourceTags(raw);
            ImInbound in = new ImInbound(
                    m.getChatId(),
                    "p2p".equalsIgnoreCase(m.getChatType()) ? ImInbound.DM : ImInbound.GROUP,
                    m.getMessageId(),
                    m.getSenderId(),
                    m.getSenderName(),
                    text,
                    m.isMentionedBot(),
                    m.isMentionAll());
            // 记住"这个 open_id 最近在哪条<b>单聊</b>里说话"：菜单事件里没有 chat_id，
            // 只能靠这条映射把"点了新建会话"落到正确的会话入口上。少了它菜单永远找不到目标。
            // 只记单聊是有意的：自定义菜单只在单聊渲染，把群聊 id 记进来会让一次菜单点击
            // 把本该私发的回复打进那个群（泄露 + 刷屏，比找不到会话严重）。
            if (!in.isGroup()) {
                dmChats.put(in.chatId(), Boolean.TRUE);
                if (in.senderId() != null && !in.senderId().isBlank()) {
                    h.onSenderSeen(in.senderId(), in.chatId());
                }
            }
            // 入站痕迹必须有：配 dm_allowlist 时要靠它拿 sender open_id，排障时也要知道
            // "消息到了没有"。只打长度与前缀，不打全文（可能含密钥）。
            log.info("飞书入站 chat={} sender={} name={} group={} mention={} 有效文字={}",
                    ImInboundUtil.shortId(in.chatId()), ImInboundUtil.shortId(in.senderId()),
                    in.senderName() == null ? "-" : in.senderName(),
                    in.isGroup(), in.mentionedBot(), in.payload().length());
            h.onMessage(in);
        } catch (Throwable t) {
            // 通道回调线程绝不能把异常抛回 SDK：会打断它的事件循环，后续消息全丢。
            log.error(t, "飞书入站处理失败 chat={}", ImInboundUtil.shortId(m.getChatId()));
        }
    }

    /**
     * 菜单点击 → 宿主。
     *
     * <p>事件体里<b>只有操作人 open_id、没有 chat_id</b>（这是飞书 menu_v6 的既成事实，
     * 不是我们解析漏了）。好消息是 SDK 的出站按 id 前缀自动选 receive_id_type
     * （{@code oc_→chat_id、ou_→open_id}，实测见 OutboundRouting 常量池），
     * 所以宿主拿 open_id 当投递目标也能把卡片发进那条单聊 —— 不必先有 chat 映射。
     */
    private void onMenuEvent(String openId, String eventKey) {
        markInbound("menu");
        ImHost h = host;
        if (h == null) {
            log.debug("飞书菜单事件早于 start 完成，丢弃 event={}", eventKey);
            return;
        }
        log.info("飞书菜单事件 operator={} event={}", ImInboundUtil.shortId(openId), eventKey);
        try {
            h.onMenuEvent(openId, eventKey);
        } catch (Throwable t) {
            // 同上：绝不把异常抛回 SDK 事件循环。
            log.error(t, "飞书菜单事件处理失败 event={}", eventKey);
        }
    }

    private void onCardAction(CardActionEvent ev) {
        markInbound("card");
        ImHost h = host;
        if (h == null) return;
        try {
            // 卡片按钮带 chat_id + 操作人 open_id，是补 open→chat 映射的第二条路
            //（比菜单事件强：它有 chat_id）。人在卡片上点一下，之后菜单点击就找得到会话了。
            // 但<b>只认已确认为单聊的 chat</b>：卡片可能被转发进群，群里的按钮点一下就把
            // 群 id 记成"这个人的当前会话入口"，下一次菜单点击（事件里没有 chat_id）就会把
            // 本该私发的会话列表/审批内容打进那个群 —— 这正是 dmChats 这张表存在的理由。
            String operator = ev.getOperatorId();
            if (operator != null && !operator.isBlank() && ev.getChatId() != null
                    && !ev.getChatId().isBlank() && Boolean.TRUE.equals(dmChats.get(ev.getChatId()))) {
                h.onSenderSeen(operator, ev.getChatId());
            }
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

    /** 记一笔"事件送到了"：任何入站回调的第一行都调它（含被策略拒绝的）。 */
    private void markInbound(String kind) {
        lastInboundAt.set(System.currentTimeMillis());
        inboundCount.incrementAndGet();
        lastInboundKind = kind;
    }

    /** 通道创建时刻：入站一条都没有时，静默时长要量到它（见 {@link #liveness()}）。 */
    private final long startedAtMs = System.currentTimeMillis();

    /**
     * 活性快照：{@code lastInboundMs}（0=本次启动从没收到）+ 累计条数 + <b>SDK 底层心跳状态</b>。
     *
     * <p>心跳只能反射读：{@code com.lark.oapi.ws.Client} 一个 getter 都没有（实测
     * {@code javap | grep -c 'public.*get'} = 0），但它有 {@code pingLoopRunning} /
     * {@code hasEverConnected} / {@code isReconnecting} / {@code reconnectCount} 四个字段，
     * 恰好是区分"连接假死"与"只是没人用"的判据 —— 光看 {@link #isConnected()} 分不出来
     * （假死时它仍返回 true，本次故障就这么骗过我们一轮）。
     *
     * <p>与 {@link FeishuMenuHook} 同理：读不到就退 {@code unknown}，绝不影响收发。
     * 字段查找不缓存（每轮只读 4 个字段、且由低频轮询线程调用，不值得为它引入
     * "字段名随版本变动后缓存到旧 Field"这个新失败模式）。
     */
    @Override
    public java.util.Map<String, String> liveness() {
        Map<String, String> m = new java.util.LinkedHashMap<>();
        long last = lastInboundAt.get();
        m.put("lastInboundMs", String.valueOf(last));
        // 一条入站都没有时，静默时长要量到"通道起来"这一刻，否则看门狗算不出静默。
        m.put("sinceStartMs", String.valueOf(System.currentTimeMillis() - startedAtMs));
        m.put("lastInboundKind", lastInboundKind == null ? "" : lastInboundKind);
        m.put("inboundCount", String.valueOf(inboundCount.get()));
        m.put("connected", String.valueOf(isConnected()));
        Object ws = rawWs();
        m.put("heartbeat", boolField(ws, "pingLoopRunning"));
        m.put("everConnected", boolField(ws, "hasEverConnected"));
        m.put("reconnecting", boolField(ws, "isReconnecting"));
        m.put("reconnectCount", numField(ws, "reconnectCount"));
        return m;
    }

    private volatile String lastInboundKind = "";

    /** 取 SDK 底层 ws 客户端（拿不到返回 null，后续反射一律退 unknown）。 */
    private Object rawWs() {
        LarkChannel c = channel;
        if (c == null) return null;
        try {
            return c.getRawWsClient();
        } catch (Throwable bad) {
            return null;
        }
    }

    /** 反射读 boolean/Boolean 字段：null=读不到；"true"/"false"=实读；"unknown"=异常。 */
    private static String boolField(Object target, String name) {
        Object v = readField(target, name);
        if (v == null) return "unknown";
        if (v instanceof Boolean b) return String.valueOf(b);
        return "unknown";
    }

    /** 反射读数值字段；读不到给空串（管理台显示"—"，不谎报 0）。 */
    private static String numField(Object target, String name) {
        Object v = readField(target, name);
        return v instanceof Number n ? String.valueOf(n.intValue()) : "";
    }

    private static Object readField(Object target, String name) {
        if (target == null) return null;
        // 沿继承链找：getClass() 万一是 SDK 内部子类，只查本类会漏字段而白报 unknown。
        for (Class<?> k = target.getClass(); k != null; k = k.getSuperclass()) {
            try {
                java.lang.reflect.Field f = k.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException same) {
                // 继续往父类找
            } catch (Throwable bad) {
                return null;    // setAccessible 被拒等：降级，不抛
            }
        }
        return null;
    }

    @Override
    public void sendText(String chatId, String text) throws Exception {
        LarkChannel c = require();
        // 分片由 SDK 的 outbound.textChunkLimit 负责，宿主不必自己切。
        c.sendSync(chatId, SendInput.text(text == null ? " " : text));
    }

    @Override
    public void sendMarkdown(String chatId, String markdown) throws Exception {
        LarkChannel c = require();
        String s = markdown == null ? " " : markdown;
        if (s.length() <= cfg.textChunkChars()) {
            c.sendSync(chatId, SendInput.markdown(s));
            return;
        }
        // 超长按<b>行</b>边界切，不按字符硬切：markdown 的 **加粗**／代码围栏常常跨几十字符，
        // 从中间切断会让后一段顶着一对没配对的星号，飞书直接把它当字面量显示。
        int limit = cfg.textChunkChars();
        StringBuilder piece = new StringBuilder();
        for (String line : s.split("\n", -1)) {
            if (piece.length() + line.length() + 1 > limit && piece.length() > 0) {
                c.sendSync(chatId, SendInput.markdown(piece.toString()));
                piece.setLength(0);
            }
            if (line.length() > limit) {          // 单行本身就超长（比如一整段 diff）：退化为硬切
                if (piece.length() > 0) {   // 先把已攒的整行发出去，再单独切这一超长行
                    c.sendSync(chatId, SendInput.markdown(piece.toString()));
                    piece.setLength(0);
                }
                for (int i = 0; i < line.length(); i += limit) {
                    c.sendSync(chatId, SendInput.markdown(line.substring(i, Math.min(line.length(), i + limit))));
                }
                continue;
            }
            if (piece.length() > 0) piece.append('\n');
            piece.append(line);
        }
        if (piece.length() > 0) c.sendSync(chatId, SendInput.markdown(piece.toString()));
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
