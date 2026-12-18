package dev.harnessj.common;

/**
 * 存储层默认值。
 */
public final class StoreDefaults {

    /** SQLite busy_timeout（毫秒）。 */
    public static final int DEF_SQLITE_BUSY_TIMEOUT_MS = 5000;
    /** 新建会话标题。 */
    public static final String DEF_SESSION_TITLE = "new session";
    /** 消息 seq 起始。 */
    public static final int DEF_SEQ_START = 1;

    /**
     * {@code recentEventPayloads} 的单次扫描硬上限（条）。
     *
     * <p>存在是为了把"调用方传了个 100 万"这种手滑收敛成一次有界查询：长会话的 event 表是几十万行
     * 量级，全读会同时卡住 HTTP 线程和 SQLite 写锁。计时类聚合取最近几百条已足够算出
     * 总耗时/最慢调用，真需要更大窗口应当改成 SQL 聚合下推，而不是把这个数调大。
     */
    public static final int DEF_EVENT_SCAN_MAX = 2000;

    private StoreDefaults() {
    }
}
