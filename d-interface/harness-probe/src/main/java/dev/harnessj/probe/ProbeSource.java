package dev.harnessj.probe;

import java.util.Map;

/**
 * 进程体检数据的提供方（契约）。
 *
 * <p>架构位置：核心模块（engine / cli / store …）握着「此刻有几个会话在跑、几条 SSE 挂着、几个审批在等人」
 * 这类只有它自己知道的运行时状态；{@code d-impl/harness-probe-agent} 只知道 JVM 层指标。本接口就是两者之间
 * 唯一的缝——核心只依赖契约（CR-11），探针摘除后注册动作自动变成无人读取的空转，不需要核心写任何
 * {@code if (probe != null)}（CR-11.2）。
 *
 * <p>实现约定（探针侧按 {@link #sample()} 的契约调用，不做二次防护以外的宽容）：
 * <ul>
 *   <li>{@link #sample()} 每 {@code HARNESS_PROBE_INTERVAL}（默认 60s）被调用一次，必须<b>廉价</b>：
 *       读内存里的计数器/map.size() 可以，走网络、走磁盘、拿写锁不行；</li>
 *   <li>不得阻塞（探针线程是唯一的采样线程，卡住＝整个体检停摆）；</li>
 *   <li>可以抛——探针会吞掉并对同源异常做一次性化（CR-7），但抛了就没有这一轮的该源数据；</li>
 *   <li>返回的键必须是 {@link ProbeKeys} 里的稳定名，值用 {@code Number}/{@code String}/{@code Boolean}
 *       （探针负责序列化，复杂类型不落快照）。</li>
 * </ul>
 */
public interface ProbeSource {

    /**
     * 源名，同时是注册表主键与快照里的前缀（例 {@code serve}、{@code store}、{@code approvals}）。
     * 建议全小写短词，快照里会拼成 {@code serve.sessionsActive} 这样的字段。
     */
    String name();

    /**
     * 当前读数。允许返回空 Map（本轮无事可报），不允许返回 null。
     *
     * @return 字段名 → 值；键用 {@link ProbeKeys} 或 {@code name + "." + 自定义} 的形式
     */
    Map<String, Object> sample();
}
