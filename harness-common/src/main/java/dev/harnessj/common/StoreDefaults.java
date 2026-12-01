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

    private StoreDefaults() {
    }
}
