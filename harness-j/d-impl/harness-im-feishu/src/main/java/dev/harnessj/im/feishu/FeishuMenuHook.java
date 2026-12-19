package dev.harnessj.im.feishu;

import com.lark.oapi.channel.LarkChannel;
import com.lark.oapi.event.EventDispatcher;
import com.lark.oapi.event.IEventHandler;
import com.lark.oapi.service.application.v6.model.Operator;
import com.lark.oapi.service.application.v6.model.P2BotMenuV6;
import com.lark.oapi.service.application.v6.model.P2BotMenuV6Data;
import com.lark.oapi.service.application.v6.model.UserId;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * 机器人自定义菜单事件（{@code application.bot.menu_v6}）的订阅桥。
 *
 * <p><b>为什么要反射</b>：本文件是实测产物 —— {@code ChannelEventDispatcherFactory.registerHandlers}
 * 只往 dispatcher 上注册了 message / reaction / cardAction / botAdded / comment 这几类
 * （见 SDK 2.9.0 字节码），<b>不含 menu_v6</b>。也就是说 {@code LarkChannel.on("…")} 那条通道事件总线
 * 根本没有菜单事件的入口：无论订阅名写成 {@code menu} 还是 {@code botMenu}，都只会静静躺在那里，
 * 表现为「后台菜单配好了、点了没有任何反应、日志里也一条都没有」——最难排的一类静默失效。
 *
 * <p>而长连接只能有一条：再起一个 {@code com.lark.oapi.ws.Client} 会和通道自己的连接争抢
 * 同一 app 的事件投递（飞书在同 app 的多条连接间<b>随机单播</b>），结果是菜单收到了、
 * 消息却一半丢——比不接菜单严重得多。所以只能把 handler 注进<b>通道自己那个 dispatcher</b>。
 *
 * <p>可行的原因：{@code LarkChannel.createWebhookDispatcher()} 是公开方法，返回的正是
 * websocket 客户端持有的同一个 {@link EventDispatcher} 实例；而 dispatcher 的分派就是查
 * {@code eventType2EventHandler} 这张 map（{@code doWithoutValidation} 的字节码里
 * {@code Map.get(header.eventType)}）。往里 put 我们的 handler 即可搭上同一趟车。
 *
 * <p><b>反射失败的降级</b>：字段名随 SDK 改名时这里只记 warn 并返回 false，
 * 菜单功能不生效，消息/卡片/流式一切照常 —— 与「飞书可摘除」同一条约束（CR-11）。
 * 失败信息里会写清楚去查什么，避免用户以为是后台没配好。
 */
final class FeishuMenuHook {

    private static final dev.harnessj.log.Log log = dev.harnessj.log.Logs.get(FeishuMenuHook.class);

    /** SDK 里的事件名常量与 {@code ImDefaults.EVENT_BOT_MENU} 同值（实现层不引契约层常量以外的东西）。 */
    static final String EVENT_TYPE = "application.bot.menu_v6";

    private static final String FIELD_HANDLERS = "eventType2EventHandler";

    private FeishuMenuHook() {
    }

    /**
     * 把菜单事件挂到通道的 dispatcher 上。
     *
     * @param channel 已创建的通道（<b>必须在 {@code start()} 之前调</b>：dispatcher 在构造时就建好，
     *                但连上之后第一条事件随时可能到，晚挂会丢首批点击）
     * @param onMenu  回调（operatorOpenId, eventKey）；任一为 null 时传空串，由宿主判定
     * @return true=已挂上
     */
    @SuppressWarnings("unchecked")
    static boolean attach(LarkChannel channel, BiConsumer<String, String> onMenu) {
        EventDispatcher dispatcher;
        try {
            // 公开入口：返回的就是 ws 客户端用的那个实例（见 LarkChannel.createWebhookDispatcher 字节码）。
            dispatcher = channel.createWebhookDispatcher();
        } catch (Throwable bad) {
            log.warn("飞书菜单事件挂载失败（拿不到 dispatcher），菜单按钮将无响应: {}", bad.toString());
            return false;
        }
        if (dispatcher == null) {
            log.warn("飞书菜单事件挂载失败：dispatcher 为 null，菜单按钮将无响应");
            return false;
        }
        Field f;
        try {
            f = EventDispatcher.class.getDeclaredField(FIELD_HANDLERS);
            f.setAccessible(true);
        } catch (Throwable bad) {
            // SDK 升级改了字段名/加了模块封装时会走到这里。菜单不生效但不影响其它功能。
            log.warn("飞书菜单事件挂载失败（{} 不可访问，SDK 结构已变），菜单按钮将无响应: {}",
                    FIELD_HANDLERS, bad.toString());
            return false;
        }
        try {
            Object raw = f.get(dispatcher);
            if (!(raw instanceof Map<?, ?> map)) {
                log.warn("飞书菜单事件挂载失败：事件表类型是 {}，不是 Map",
                        raw == null ? "null" : raw.getClass().getName());
                return false;
            }
            Map<String, IEventHandler<?>> handlers = (Map<String, IEventHandler<?>>) map;
            if (handlers.containsKey(EVENT_TYPE)) {
                // 重复 start（通道被建了两次）会走到这里。同样把表打出来：
                // 这条路径下"已订阅"其实不是我们注入的，只记 debug 会让日志里
                // 看不出"到底是谁在处理菜单事件"，而注入成功与否正是排查关键。
                log.info("飞书菜单事件已有处理者，跳过注入（可能重复 start）；事件表（{} 项）= {}",
                        handlers.size(), new java.util.TreeSet<>(handlers.keySet()));
                return true;
            }
            handlers.put(EVENT_TYPE, new MenuHandler(onMenu));
            // 把注入后的事件表整张打出来：这行是排查"点了菜单毫无反应"的第一手证据。
            // 只看到"已订阅"仍不足以证明链路通 —— 真正决定事件能否命中 handler 的是这张表里
            // <b>最终</b>有没有 EVENT_TYPE 这个 key，以及 SDK 自己注册了哪些（用于对比是否被覆盖）。
            // 每次启动只打一行，键名总长约二三百字符，代价可忽略。
            log.info("飞书菜单事件已订阅 {}；注入后 dispatcher 事件表（{} 项）= {}",
                    EVENT_TYPE, handlers.size(), new java.util.TreeSet<>(handlers.keySet()));
            return true;
        } catch (Throwable bad) {
            log.warn("飞书菜单事件挂载失败（写入事件表异常），菜单按钮将无响应: {}", bad.toString());
            return false;
        }
    }

    /**
     * 菜单事件处理者。
     *
     * <p>刻意实现 {@link IEventHandler} 而<b>不</b>继承 SDK 的
     * {@code ApplicationService$P2BotMenuV6Handler}：那个内部抽象类由 SDK 的 EventDispatcher
     * 构造器注册路径引用，一旦某版本删掉它，我们的类就 NoClassDefFoundError —— 连整个
     * 飞书通道都起不来。自己实现接口只依赖 BaseEventV2/P2BotMenuV6 这些稳定模型类。
     */
    private static final class MenuHandler implements IEventHandler<P2BotMenuV6> {

        private final BiConsumer<String, String> onMenu;

        MenuHandler(BiConsumer<String, String> onMenu) {
            this.onMenu = onMenu;
        }

        @Override
        public P2BotMenuV6 getEvent() {
            // dispatcher 用它拿 Class 做 gson 反序列化目标，必须给一个非 null 实例。
            return new P2BotMenuV6();
        }

        @Override
        public void handle(P2BotMenuV6 ev) {
            // 这里绝不能抛：dispatcher 抛出会被 ws 层当成连接异常处理（实测它会走
            // HandlerNotFoundException 分支之外的通用异常日志路径），一条畸形菜单事件
            // 不该影响到同一条长连接上的消息投递。
            try {
                String openId = "";
                String eventKey = "";
                P2BotMenuV6Data d = ev == null ? null : ev.getEvent();
                if (d != null) {
                    eventKey = d.getEventKey() == null ? "" : d.getEventKey().trim();
                    Operator op = d.getOperator();
                    UserId ids = op == null ? null : op.getOperatorId();
                    if (ids != null && ids.getOpenId() != null) openId = ids.getOpenId().trim();
                }
                onMenu.accept(openId, eventKey);
            } catch (Throwable bad) {
                log.error(bad, "飞书菜单事件处理失败");
            }
        }
    }
}
