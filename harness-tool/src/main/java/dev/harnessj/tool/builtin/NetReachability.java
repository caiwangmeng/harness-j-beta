package dev.harnessj.tool.builtin;

import dev.harnessj.common.ToolDefaults;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 网络可达性缓存（host → 结果/耗时/TTL）。
 *
 * <p>动机来自真实会话：模型为确认某个域名能不能访问，连换 4~5 个 URL 各花一轮（每轮都要
 * 全额重放上下文）。把探测结果缓存住，同一 host 在 TTL 内直接给结论，省掉重复试探。
 */
public final class NetReachability {

    public static final long TTL_MS = ToolDefaults.DEF_NET_TTL_MS;
    private static final Map<String, Entry> CACHE = new ConcurrentHashMap<>();

    private NetReachability() {
    }

    public static void put(String host, boolean ok, int status, long ms) {
        if (host == null || host.isBlank()) return;
        CACHE.put(host.toLowerCase(), new Entry(ok, status, ms, System.currentTimeMillis()));
    }

    /**
     * 返回「TTL 内的已知结论」文本，未知返回 null。
     */
    public static String recent(String host) {
        if (host == null) return null;
        Entry e = CACHE.get(host.toLowerCase());
        if (e == null || System.currentTimeMillis() - e.at() > TTL_MS) return null;
        long ago = (System.currentTimeMillis() - e.at()) / 1000;
        return e.ok()
                ? "（缓存：" + ago + "s 前探测可达，HTTP " + e.status() + "，" + e.ms() + "ms）"
                : "（缓存：" + ago + "s 前探测不可达" + (e.status() > 0 ? "，HTTP " + e.status() : "")
                + "，耗时 " + e.ms() + "ms）";
    }

    public static int size() {
        return CACHE.size();
    }

    public static void clear() {
        CACHE.clear();
    }

    private record Entry(boolean ok, int status, long ms, long at) {
    }
}
