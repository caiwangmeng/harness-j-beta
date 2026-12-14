package dev.harnessj.log.spi;

import dev.harnessj.log.Level;

import java.util.Map;

/**
 * 日志实现 SPI。业务代码看不到这个包——只有 {@link dev.harnessj.log.Logs} 与具体实现模块
 * （{@code harness-log-log4j2} / 内置 simple）会引用它。
 *
 * <p>约定（实现方必须遵守）：
 * <ul>
 *   <li>{@link #initialize()} 允许抛，抛了门面会回退下一个候选实现，绝不因日志起不来拖死主流程；</li>
 *   <li>{@link #write} 收到的是<b>已渲染</b>的字符串与已排序的维度，实现方只负责落地与自己的级别过滤；</li>
 *   <li>{@link #enabled} 必须是廉价读（volatile int 级别即可），它会被主循环每轮调用。</li>
 * </ul>
 */
public interface LogProvider {

    /** 稳定标识，供 {@code -Dharness.log.provider=} 选择。 */
    String id();

    /** 候选排序：数值大者优先。内置 simple 为 0，外部实现应 > 0。 */
    int priority();

    default void initialize() throws Exception {
    }

    default void shutdown() {
    }

    /** 门面级别配置变化时回调（实现方据此同步自己的级别门槛）。 */
    default void levelsChanged() {
    }

    /** 实现方自己的配置是否允许该 logger 输出该级别（与门面的 {@code Levels} 取交集）。 */
    boolean enabled(String logger, Level level);

    void write(String logger, Level level, Map<String, Object> tags, String message, Throwable error);

    /** 一行说明，供 {@code harness --log-info} 之类的自检输出。 */
    default String describe() {
        return id();
    }
}
