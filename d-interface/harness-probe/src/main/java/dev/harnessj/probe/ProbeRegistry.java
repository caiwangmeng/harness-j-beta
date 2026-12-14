package dev.harnessj.probe;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 体检数据提供方的注册表（契约层唯一的静态状态）。
 *
 * <p>为什么放在契约层而不是实现层：注册方（未来的核心代码）与读取方（{@code d-impl/harness-probe-agent}）
 * 必须看到<b>同一个</b>表，而实现层是可摘除的——所以表只能长在摘不掉的那一层。
 *
 * <p>实现摘除后的语义（CR-11.2 硬性要求的「无实现即空转」）：{@link #register} 照常成功、表继续涨，
 * 只是没人读；<b>不打日志、不报错、不告警</b>——没有消费者是常态，不是异常。表按 name 收敛，
 * 同名替换，因此即便长期无人读取也不会无界增长（增长上界 = 注册过的不同 name 数）。
 *
 * <p>类加载副本：agent jar 与本模块若同时进入 classpath，只会有一份 {@code dev.harnessj.probe.*}
 * 被系统类加载器选中（同名同类），因此不存在「注册进 A 副本、探针读 B 副本」的问题；
 * 但不要在 agent jar 里把本契约改包名内联，那会造出第二份互不相通的表。
 */
public final class ProbeRegistry {

    private static final ConcurrentHashMap<String, ProbeSource> SOURCES = new ConcurrentHashMap<>();

    private ProbeRegistry() {
    }

    /**
     * 注册（同名替换，返回被替换掉的旧源；{@code null} 表示新增）。
     * 允许在探针未启用时调用。{@code null} 与 name 为空的源直接忽略。
     */
    public static ProbeSource register(ProbeSource source) {
        if (source == null || source.name() == null || source.name().isBlank()) return null;
        return SOURCES.put(source.name(), source);
    }

    /** 按名摘除（会话结束、端点下线时调用，防止历史源被永久持有）。 */
    public static ProbeSource unregister(String name) {
        return name == null ? null : SOURCES.remove(name);
    }

    /**
     * 当前源，按 name 排序的稳定视图——快照字段顺序要可 diff，不能跟着 hash 抖动。
     * 返回的是新列表，调用方（探针）持有它迭代时不受后续注册影响。
     */
    public static List<ProbeSource> sources() {
        List<ProbeSource> out = new ArrayList<>(SOURCES.values());
        out.sort(Comparator.comparing(ProbeSource::name));
        return out;
    }

    /** 仅用于自检输出（"当前挂了几个源"），不作为业务分支条件。 */
    public static int size() {
        return SOURCES.size();
    }

    /** name → 源，给测试与未来的按名查询用；不可变视图。 */
    public static Map<String, ProbeSource> named() {
        return Map.copyOf(SOURCES);
    }
}
