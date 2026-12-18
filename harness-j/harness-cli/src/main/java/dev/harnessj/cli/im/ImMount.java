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
        ImMount m = new ImMount();
        try {
            m.doMount(runner, store, bus, approvals, questions, workDir, dataDir);
        } catch (Throwable t) {
            // 到这里说明连"读配置"这步都炸了（磁盘故障之类）。如实说，但绝不上抛。
            log.warn("IM 通道装配失败，本次仅 Web/CLI 可用: {}", t.toString());
        }
        return m;
    }

    private void doMount(Runner runner, SessionStore store, EventBus bus,
                         ApprovalManager approvals, QuestionManager questions,
                         Path workDir, Path dataDir) {
        ImConfig cfg = ImSettings.load(workDir, dataDir);
        if (!cfg.enabled()) {
            // 没启用是绝大多数人的默认状态，用 debug：每次启动都提示一行 info 是噪音。
            log.debug("IM 通道未启用（配置 {}）", ImSettings.configHint(workDir, dataDir));
            return;
        }
        ImChannelProvider provider = ImChannelLoader.byName(cfg.channel());
        if (provider == null) {
            log.warn("IM 已启用但没找到通道实现（可用={}）。请构建 d-impl/harness-im-feishu "
                            + "并把产物 jar 放到 classpath（bin/harness-j 会自动挂）",
                    ImChannelLoader.names());
            return;
        }
        if (!provider.available(cfg)) {
            log.warn("IM 通道 {} 不可用：配置不完整（需 app_id/app_secret），本次不连接", provider.name());
            return;
        }

        ImBindings bindings = ImBindings.load(dataDir);
        ImBridge br = new ImBridge(runner, store, approvals, questions, cfg, bindings);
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
        if (seconds <= 0) {
            log.debug("IM 待办轮询已关闭（pending_poll_seconds<=0）");
            return;
        }
        poller = Thread.ofVirtual().name("h-im-poll").start(() -> {
            while (!stopped) {
                try {
                    Thread.sleep(seconds * 1000L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (stopped) return;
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

    /** 一行状态，serve 横幅里只在启用时打印。 */
    public String describe() {
        return mounted() ? "IM 已接入" : "IM 未接入";
    }
}
