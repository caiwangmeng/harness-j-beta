package dev.harnessj.im;

import java.util.ArrayList;
import java.util.List;
import java.util.ServiceLoader;

/**
 * 通道发现入口（契约层的"无行为注册表"）：只负责把实现层的 {@link ImChannelProvider} 找出来，
 * 不做任何选择策略，也<b>不创建实例</b>（创建归装配层，见 {@link ImChannelProvider#create}）。
 *
 * <p>刻意用 {@link ServiceLoader} 而不是 new：核心模块不得 import {@code d-impl} 的类型
 * （DependencyGateTest 的「核心代码不得依赖实现层」）。装配层（harness-cli）调本类，
 * 实现 jar 在 classpath 上就拿到 provider，不在就是空列表——**这正是"飞书可摘除"的技术落点**。
 *
 * <p>失败必须静默：找不到实现、SPI 元数据损坏，都只返回空列表。装配层看到空列表记一行日志继续跑，
 * 绝不能让飞书问题打断 serve 启动。
 */
public final class ImChannelLoader {

    private ImChannelLoader() {
    }

    /** 发现全部可用通道 provider（可能为空）。 */
    public static List<ImChannelProvider> load() {
        List<ImChannelProvider> out = new ArrayList<>();
        try {
            for (ImChannelProvider p : ServiceLoader.load(ImChannelProvider.class)) {
                if (p != null && p.name() != null && !p.name().isBlank()) out.add(p);
            }
        } catch (Throwable bad) {
            // ServiceConfigurationError / NoClassDefFoundError（实现 jar 缺失或被 shade 剔掉）
            // 都属"这个通道不可用"，不是"工程坏了"。静默吞掉，交给装配层记日志。
        }
        return out;
    }

    /**
     * 按名字取 provider（大小写不敏感）；取不到返回 null。
     *
     * <p>装配层用 {@code ImChannelLoader.byName("feishu")}。传 null/空表示"取第一个可用通道"，
     * 便于只挂一个实现时不必配 channel 名。
     */
    public static ImChannelProvider byName(String name) {
        List<ImChannelProvider> all = load();
        if (all.isEmpty()) return null;
        if (name == null || name.isBlank()) return all.get(0);
        for (ImChannelProvider p : all) {
            if (name.equalsIgnoreCase(p.name())) return p;
        }
        return null;
    }

    /** classpath 上是否存在任何通道实现（用于状态展示，不代表已启用/已连接）。 */
    public static boolean available() {
        return !load().isEmpty();
    }

    /** 已发现通道的名字列表（日志里一行说清"这个 jar 里带了哪些通道"）。 */
    public static List<String> names() {
        List<String> out = new ArrayList<>();
        for (ImChannelProvider p : load()) out.add(p.name());
        return out;
    }
}

