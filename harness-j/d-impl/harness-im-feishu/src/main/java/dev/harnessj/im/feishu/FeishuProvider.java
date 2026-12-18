package dev.harnessj.im.feishu;

import dev.harnessj.im.ImChannel;
import dev.harnessj.im.ImChannelProvider;
import dev.harnessj.im.ImConfig;

/**
 * 飞书通道 provider（{@code META-INF/services/dev.harnessj.im.ImChannelProvider} 的实现）。
 *
 * <p>装配流程由宿主掌控：{@code ImChannelLoader.byName("feishu")} → {@link #available} →
 * {@link #create} → {@code channel.start(host)}。本类无状态，可被反复调用。
 */
public final class FeishuProvider implements ImChannelProvider {

    public static final String NAME = "feishu";

    /** 无参构造：ServiceLoader 需要。绝不在构造里碰网络或读配置。 */
    public FeishuProvider() {
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String describe() {
        return "飞书长连接通道（LarkChannel / websocket）";
    }

    @Override
    public boolean available(ImConfig config) {
        // 只看凭据在不在，不做任何网络探测：装配层可能在 serve 启动路径上调到这里。
        return config != null && config.ready();
    }

    @Override
    public ImChannel create(ImConfig config) {
        return new FeishuChannel(config);
    }
}
