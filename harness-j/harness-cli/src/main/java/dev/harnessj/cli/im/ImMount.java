package dev.harnessj.cli.im;

import dev.harnessj.event.EventBus;
import dev.harnessj.im.ImChannel;
import dev.harnessj.im.ImChannelLoader;
import dev.harnessj.im.ImChannelProvider;
import dev.harnessj.im.ImConfig;
import dev.harnessj.permission.ApprovalManager;
import dev.harnessj.permission.QuestionManager;
import dev.harnessj.store.SessionStore;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * IM 通道的装配入口：serve 只需在 {@code start()} 末尾调一次 {@link #mount}，其余都在本类内。
 *
 * <p><b>本类是「飞书不是必须的」这条约束的执行点</b>，因此它的设计准则只有一条：
 * 任何一步不满足就安静地什么都不做，绝不抛异常、绝不打断 serve 启动。具体分四种"不做"：
 * <ol>
 *   <li>配置未启用（缺文件 / enabled=false / 解析失败）→ 直接返回，连实现类都不会被加载；</li>
 *   <li>classpath 上没有通道实现 jar → {@link ImChannelLoader} 返回空，记一行 info；</li>
 *   <li>实现建不起来 / 长连接握手失败 → 记 warn，Web 与 CLI 照常服务；</li>
 *   <li>运行期通道彻底死掉 → 只影响 IM 自己（事件订阅者内部吞异常，引擎不感知）。</li>
 * </ol>
 *
 * <p>刻意不做的事：不重试到无限（用户会以为已连上）；不在失败时改配置里的 enabled
 * （配置是用户写的，我们只读）；不把失败信息塞进 HTTP 响应（那是 Web 端的事）。
 */
public final class ImMount {

    private static final dev.harnessj.log.Log log = dev.harnessj.log.Logs.get(ImMount.class);

    private ImBridge bridge;
    private ImReporter reporter;
    /** chat→session 映射：即使通道没起来也要留着给网页管理台读（它不依赖飞书连接）。 */
    private ImBindings bindings = ImBindings.load(null);
    /**
     * 生效中的通道配置（未启用时是 {@link ImConfig#disabled()}）。
     *
     * <p>刻意留一份：网页管理台要在<b>通道没起来</b>时也能回显"后台菜单该填哪个事件标识"，
     * 否则用户最容易卡住的那一步（菜单点了没反应）反而查不到依据。
     */
    private volatile ImConfig cfg = ImConfig.disabled();
    /** serve 报来的访问地址；mount 之前先存着，bridge 建好后立刻补发（否则卡片永远没有网页按钮）。 */
    private volatile String webBase = "";

    // ---------- 网页会话管理台用的转发（IM 未接入时全部安全空转） ----------

    /**
     * 为什么走 ImMount 转发而不让 ServeCommand 直接拿 ImBridge：
     * {@code ImBridge} 的多数方法是包私有的（它只对通道层公开 ImHost 契约），
     * ServeCommand 在 {@code dev.harnessj.cli} 包，跨包拿不到。本类是装配层的门面，
     * 由它做 null 判断比让 HTTP 处理器到处判空更省心 —— 未启用飞书时 bridge 就是 null。
     */

    /** 当前 chat↔session 绑定快照（网页左栏）。未接入时返回空表。 */
    public java.util.Map<String, String> boundChats() {
        return bindings.snapshot();
    }

    /** open_id→chat 映射快照：菜单事件只有 open_id，网页上看得懂"这条 chat 是谁"。 */
    public java.util.Map<String, String> openChats() {
        return bindings.openSnapshot();
    }

    /** 某条 chat 用过的会话（最近在前）。 */
    public List<String> chatHistory(String chatId) {
        return bindings.history(chatId);
    }

    /** 会话的用户命名（没有则空串，网页退回引擎标题）。 */
    public String nameOf(String sessionId) {
        String n = bindings.nameOf(sessionId);
        return n == null ? "" : n;
    }

    /** 该会话是否被别的 chat 占着（网页上要标出来，避免用户以为能随便接管）。 */
    public String chatOf(String sessionId) {
        return bindings.chatOf(sessionId);
    }

    /** 把会话列表卡片推到这条 chat（网页上的「发到飞书」）。返回错误信息，null=已发出。 */
    public String pushSessions(String chatId) {
        ImBridge b = bridge;
        if (b == null) return "IM 通道未接入，发不出去";
        return b.pushSessions(chatId);
    }

    /** 网页新建会话并绑定；未接入时返回 null（调用方据此报错，不静默）。 */
    public String newSession(String chatId, String workDir) {
        ImBridge b = bridge;
        return b == null ? null : b.newSessionFromWeb(chatId, workDir);
    }

    /**
     * 网页改名（与 /rename 同一实现）。
     *
     * <p>刻意只在通道接入时才写：命名存在 IM 私有文件里，未启用飞书时不该凭空多出这个文件
     * （"不启用不影响其他功能"这条约束也包括不多写状态）。
     */
    public void renameIfMounted(String sessionId, String name) {
        ImBridge b = bridge;
        if (b != null) b.renameFromWeb(sessionId, name);
    }

    /** 网页切换：返回错误信息，null=成功。未接入直接报不可用，而不是假装切好了。 */
    public String switchSession(String chatId, String sessionId) {
        ImBridge b = bridge;
        return b == null ? "IM 通道未接入，无法切换" : b.switchFromWeb(chatId, sessionId);
    }

    /** 会话被删除后清理绑定（返回受影响 chat 数）。 */
    public int forgetSession(String sessionId) {
        return bindings.forget(sessionId);
    }

    /**
     * 网页管理台的 chat 行数据。
     *
     * <p>与 {@link #boundChats()} 的分工：那个只给绑定快照（轻量、未接入也能读，
     * 因为它是纯 {@link ImBindings} 投影）；本方法要跑 busy 判定与待办计数，
     * <b>只有 bridge 在时才有效</b>，未接入时返回空表，由页面显示"IM 未接入"。
     */
    public List<ImBridge.ChatRow> chats() {
        ImBridge b = bridge;
        return b == null ? List.of() : b.chats();
    }

    /** 网页管理台的配置回显（菜单别名、侧边栏模式、通道连通性）。未接入时也能读，方便照抄别名去配后台。 */
    public Map<String, String> consoleMeta() {
        ImBridge b = bridge;
        if (b != null) return b.consoleMeta();
        // 通道没起来时没有 bridge，但"该填什么事件标识"这件事照样要能查到 ——
        // 用户此刻多半正在排查"菜单点了没反应"，缺这份回显就只能去翻源码。
        Map<String, String> m = new java.util.LinkedHashMap<>();
        ImConfig cfg = this.cfg;
        m.put("mounted", "false");
        m.put("connected", "false");
        m.put("channel", cfg.channel());
        m.put("bot", "");
        m.put("base", webBase);
        m.put("appMode", cfg.webAppMode());
        m.put("menuEnabled", String.valueOf(cfg.menuEnabled()));
        m.put("menuNew", String.join(" / ", cfg.menuNewSessionKeys()));
        m.put("menuList", String.join(" / ", cfg.menuListSessionKeys()));
        m.put("menuConsole", String.join(" / ", cfg.menuConsoleKeys()));
        m.put("menuHelp", String.join(" / ", cfg.menuHelpKeys()));
        m.put("listLimit", String.valueOf(cfg.sessionListLimit()));
        m.put("shareWeb", String.valueOf(cfg.shareWebSessions()));
        return m;
    }

    /** 未接入时返回错误信息而不是静默：页面要能说出"为什么这里没数据"。 */
    public String bindOpen(String openId, String chatId) {
        ImBridge b = bridge;
        if (b == null) return "IM 通道未接入，无需绑定";
        return b.bindOpenChat(openId, chatId);
    }

    /** 主动把卡片/链接推到某条 chat（网页上的「重新发给我」）。返回错误信息，null=已发出。 */
    public String nudge(String chatId, String what) {
        ImBridge b = bridge;
        if (b == null) return "IM 通道未接入";
        return b.nudge(chatId, what);
    }

    // ---------- 管理台后端面（ServeCommand 只认这三个方法） ----------

    /** {@code GET /api/im}。 */
    public String consoleOverview() {
        return console().overviewJson();
    }

    /** {@code POST /api/im}。 */
    public String consoleAction(com.fasterxml.jackson.databind.JsonNode body) {
        return console().actionJson(body);
    }

    /**
     * 管理台的取数器。懒建而不是在 {@link #mount} 里 new：挂载失败/未启用时也要能用
     * （搜索与重命名不依赖飞书连接，见 {@link ImConsole} 的类注释），而它需要的
     * store/approvals 只在 mount 参数里出现一次，存成字段会把"未启用也留状态"这条弄脏。
     */
    private ImConsole console() {
        ImConsole c = console;
        if (c == null) {
            synchronized (this) {
                c = console;
                if (c == null) {
                    c = new ImConsole(this, heldStore, heldApprovals, heldQuestions, heldRunner);
                    console = c;
                }
            }
        }
        return c;
    }

    /** mount 期间记下、供管理台取数用（未启用飞书时全是 null，管理台走不到这里）。 */
    private volatile Runner heldRunner;
    private volatile SessionStore heldStore;
    private volatile ApprovalManager heldApprovals;
    private volatile QuestionManager heldQuestions;
    private volatile ImConsole console;

    private Thread poller;
    private volatile boolean stopped;

    private ImMount() {
    }

    /**
     * 尝试挂载 IM 通道。永远返回实例（可能内部啥都没干），调用方无需判空。
     *
     * @param runner 宿主能力（由 ServeCommand 用 lambda 提供，保证 busy 单 run 语义只有一处实现）
     */
    public static ImMount mount(Runner runner, SessionStore store, EventBus bus,
                                ApprovalManager approvals, QuestionManager questions,
                                Path workDir, Path dataDir) {
        return mount(runner, store, bus, approvals, questions, workDir, dataDir, null);
    }

    /**
     * 同一件事，但配置由调用方给（{@code null}= 走 {@link ImSettings#load}）。
     *
     * <p>留这个口子的唯一理由是让管理台能被单测覆盖：{@code ImSettings.load} 会往磁盘上找
     * {@code self/feishu/feishu_config.json}，测试跑它等于<b>读开发机上的真实凭据</b>，
     * 结果还随那台机器配没配飞书而变（今天绿、明天红）。配置装载与装配过程本就该分两层。
     */
    static ImMount mount(Runner runner, SessionStore store, EventBus bus,
                         ApprovalManager approvals, QuestionManager questions,
                         Path workDir, Path dataDir, ImConfig forced) {
        ImMount m = new ImMount();
        // 先记下这四个再进 doMount：管理台在<b>飞书没接通</b>时也要能搜索/重命名（那是引擎能力，
        // 与长连接无关），而 doMount 会在"未启用/没实现 jar/握手失败"三条路上提前 return。
        // 放到 doMount 内部去赋值，就等于让排障页面在最需要它的时候恰好没数据。
        m.heldRunner = runner;
        m.heldStore = store;
        m.heldApprovals = approvals;
        m.heldQuestions = questions;
        try {
            m.doMount(runner, store, bus, approvals, questions, workDir, dataDir, forced);
        } catch (Throwable t) {
            // 到这里说明连"读配置"这步都炸了（磁盘故障之类）。如实说，但绝不上抛。
            log.warn("IM 通道装配失败，本次仅 Web/CLI 可用: {}", t.toString());
        }
        return m;
    }

    private void doMount(Runner runner, SessionStore store, EventBus bus,
                         ApprovalManager approvals, QuestionManager questions,
                         Path workDir, Path dataDir, ImConfig forced) {
        ImConfig cfg = forced != null ? forced : ImSettings.load(workDir, dataDir);
        // 先存进字段再判 enabled：管理台的别名回显在未启用时也要有依据（见 consoleMeta）。
        // 只有真的读到配置才覆盖，disabled() 的默认值不该把上一次装载的结果盖掉。
        this.cfg = cfg;
        if (!cfg.enabled()) {
            // 没启用是绝大多数人的默认状态，用 debug：每次启动都提示一行 info 是噪音。
            log.debug("IM 通道未启用（配置 {}）", ImSettings.configHint(workDir, dataDir));
            return;
        }
        ImChannelProvider provider = ImChannelLoader.byName(cfg.channel());
        if (provider == null) {
            log.warn("IM 已启用但没找到通道实现（可用={}）。请构建 d-impl/harness-im-feishu "
                            + "并把产物 jar 放到 classpath（bin/harness-j.sh 会自动挂）",
                    ImChannelLoader.names());
            return;
        }
        if (!provider.available(cfg)) {
            log.warn("IM 通道 {} 不可用：配置不完整（需 app_id/app_secret），本次不连接", provider.name());
            return;
        }

        ImBindings bs = ImBindings.load(dataDir);
        this.bindings = bs;
        ImBridge br = new ImBridge(runner, store, approvals, questions, cfg, bs);
        // 基址可能在 mount 之前就由 serve 设好（start 顺序变化时），这里补发一次，
        // 否则卡片上的「打开会话管理台」按钮会因为时序而静默消失。
        br.setWebBase(webBase);
        ImChannel channel;
        try {
            channel = provider.create(cfg);
        } catch (Throwable bad) {
            log.warn("IM 通道 {} 创建失败，本次不接入: {}", provider.name(), bad.toString());
            return;
        }
        br.attach(channel);

        // 事件订阅必须在 start 之前挂：否则握手期间产生的第一批事件会丢
        //（表现为"审批卡片有时收不到"——最难复现的一类问题）。
        ImReporter rep = new ImReporter(bus, br);
        rep.attach();

        try {
            channel.start(br);
        } catch (Throwable bad) {
            log.warn("IM 通道 {} 启动失败，本次仅 Web/CLI 可用: {}", provider.name(), bad.toString());
            try {
                channel.close();
            } catch (Throwable ignored) {
            }
            return;
        }

        this.bridge = br;
        this.reporter = rep;
        startPoller(br, cfg);
        log.info("IM 通道已接入：{}（会话绑定 {} 条，来源 {}）",
                provider.describe(), bindings.size(), ImSettings.configHint(workDir, dataDir));
    }

    /**
     * 待办兜底轮询线程。
     *
     * <p>审批/提问事件只推一次、错过不重送，而 IM 侧没有 SSE 那样的重连补发。
     * 所以除了订阅事件，还要定时扫 {@code snapshot(null)} 把漏推的补上——
     * 否则就是一条挂到 15 分钟超时、整轮作废的悬空审批。
     */
    private void startPoller(ImBridge br, ImConfig cfg) {
        int seconds = cfg.pendingPollSeconds();
        int stale = cfg.watchdogStaleSeconds();
        // 两件事共用这条线程，但开关各自独立：关掉待办轮询不该顺带把活性看门狗也关掉
        //（本次故障要的正是看门狗）。节拍取两者里更紧的那个，且不低于 15 秒免得空转。
        int tickCandidate = seconds <= 0 ? Integer.MAX_VALUE : seconds;
        if (stale > 0) tickCandidate = Math.min(tickCandidate, Math.max(15, stale / 4));
        if (tickCandidate == Integer.MAX_VALUE) {
            log.debug("IM 待办轮询与活性看门狗均已关闭（pending_poll_seconds<=0 且 watchdog_stale_seconds<=0）");
            return;
        }
        final int tick = tickCandidate;          // lambda 里要用，必须 effectively final
        final int pendingEvery = seconds;
        // 初值取当下：与原实现"先睡一个周期再跑"的语义一致（首轮不立刻扫 snapshot）。
        // 用 AtomicLong 而非局部变量：它要在 lambda 里被改写。
        final java.util.concurrent.atomic.AtomicLong lastPendingAt =
                new java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis());
        poller = Thread.ofVirtual().name("h-im-poll").start(() -> {
            while (!stopped) {
                try {
                    Thread.sleep(tick * 1000L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (stopped) return;
                long now = System.currentTimeMillis();
                // 活性检查独立于待办轮询执行，且排在前面：它比补推更"该出声"，
                // 不能被后者的异常带偏，也不该因为待办关掉而不跑。
                try {
                    br.checkLiveness();
                } catch (Throwable t) {
                    log.debug("IM 活性检查异常（继续下一轮）: {}", t.toString());
                }
                if (pendingEvery <= 0) continue;   // 只看门狗开着时不跑待办补推
                // 待办补推要按<b>它自己</b>的节拍走：上面那个 tick 是为了迁就看门狗而取的最小值，
                // 直接拿它当待办周期会让 snapshot 被高频扫描（pending=600s、stale=60s 时快 40 倍）。
                if (now - lastPendingAt.get() < pendingEvery * 1000L) continue;
                lastPendingAt.set(now);
                try {
                    br.pollPending();
                } catch (Throwable t) {
                    log.debug("IM 待办轮询异常（继续下一轮）: {}", t.toString());
                }
            }
        });
    }

    /** 幂等收尾：serve 退出路径与测试都用它。 */
    public void unmount() {
        if (stopped) return;
        stopped = true;
        Thread p = poller;
        poller = null;
        if (p != null) p.interrupt();
        ImBridge b = bridge;
        bridge = null;
        reporter = null;
        if (b != null) {
            try {
                b.stop();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 是否真的接上了（供横幅/状态展示；false 表示本次只有 Web/CLI）。 */
    public boolean mounted() {
        return bridge != null;
    }

    /** 桥接器（未接入时为 null）：网页会话管理台的切换/新建/推卡片要走它，避免第二套绑定规则。 */
    public ImBridge bridge() {
        return bridge;
    }

    /** chat→session 映射（未接入时返回空表实例，调用方不必判 null）。 */
    public ImBindings bindings() {
        return bindings;
    }

    /**
     * 注入 serve 的实际访问地址，供会话列表卡片拼「打开会话管理台」链接。
     *
     * <p>未挂载时也要记下（只是此刻没有 bridge 可用）：挂载在 serve 启动路径上只发生一次，
     * 顺序若变成"先挂载后 start"，漏存会让卡片永远没有网页按钮。
     */
    public void setWebBase(String base) {
        this.webBase = base == null ? "" : base.trim();
        ImBridge b = bridge;
        if (b != null) b.setWebBase(webBase);
    }

    /** 挂载完成后补发基址；参数是 {@link #mount} 的返回值本身，便于链式调用。 */
    public ImMount withWebBase(String base) {
        setWebBase(base);
        return this;
    }

    /**
     * 配置里是否启用过 IM（与 {@link #mounted()} 不同：启用了但握手失败也算 true）。
     *
     * <p>横幅靠它决定"要不要提飞书"：未启用时不该出现任何飞书字样——
     * 《20261218_飞书停用与禁用》的验收判据就是"禁用态零飞书痕迹、Web/CLI 逐字节一致"，
     * 顺手加一行"提示你去配飞书"就把那条试金石弄脏了。
     */
    public boolean enabled() {
        return cfg.enabled();
    }

    /** 一行状态，serve 横幅里只在启用时打印。 */
    public String describe() {
        return mounted() ? "IM 已接入" : "IM 未接入";
    }
}
