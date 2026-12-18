package dev.harnessj.im;

/**
 * 通道 provider SPI：{@code META-INF/services/dev.harnessj.im.ImChannelProvider} 的声明类型。
 *
 * <p>为什么发现的是 provider 而不是 {@link ImChannel} 本身：ServiceLoader 迭代到元素时就会调
 * 无参构造，而"是否真要建这条通道"取决于配置（enabled/凭据）。若 SPI 直接暴露 ImChannel，
 * 装配层还没读配置就已经把通道对象 new 出来了——飞书实现里若构造期就连网，
 * 就违背了「不启用不影响其他功能」这条硬约束（连加载都该是惰性的）。
 *
 * <p>实现层约定：
 * <ol>
 *   <li>{@link #name()} 必须纯字面量返回，不得依赖配置或网络；</li>
 *   <li>{@link #available(ImConfig)} 用于自检（如缺凭据直接 false），装配层据此跳过 create；</li>
 *   <li>{@link #create(ImConfig)} 只允许建对象，<b>不许连网</b>；连接发生在
 *       {@link ImChannel#start(ImHost)}；</li>
 *   <li>构造与 create 抛出的任何异常都会被装配层吞掉并降级为 warn。</li>
 * </ol>
 */
public interface ImChannelProvider {

    /** 通道名，配置里 {@code im.channel} 的取值，如 {@code feishu}。 */
    String name();

    /** 人类可读的一行说明（状态展示用，如「飞书长连接通道」）。 */
    default String describe() {
        return name();
    }

    /** 配置下是否可建通道（缺凭据等返回 false，别等到 start 才报错）。 */
    boolean available(ImConfig config);

    /** 建通道实例（不连接）。 */
    ImChannel create(ImConfig config);
}
