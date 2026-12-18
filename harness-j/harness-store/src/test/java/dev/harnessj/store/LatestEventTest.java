package dev.harnessj.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 事件日志的"当前状态"读回（{@code latestEventPayload}）：上下文快照给 /api/stats 用，
 * 语义是"同类事件最后一条"，必须按写入序、且按 type/session 隔离。内存版与 SQLite 版一致。
 */
class LatestEventTest {

    @TempDir
    Path dir;

    private static void assertSemantics(SessionStore store) {
        assertNull(store.latestEventPayload("s1", "context_window"), "没写过必须返回 null（页面据此显示未知）");

        store.appendEvent("s1", "context_window", "{\"used\":100}");
        store.appendEvent("s1", "overflow_check", "{\"used\":999999}");
        store.appendEvent("s1", "context_window", "{\"used\":260000}");
        store.appendEvent("s2", "context_window", "{\"used\":7}");

        assertEquals("{\"used\":260000}", store.latestEventPayload("s1", "context_window"),
                "同类型取最后一条，实际=" + store.latestEventPayload("s1", "context_window"));
        assertEquals("{\"used\":7}", store.latestEventPayload("s2", "context_window"), "会话之间不得串味");
        assertNull(store.latestEventPayload("s2", "overflow_check"));
        assertNull(store.latestEventPayload("nope", "context_window"));
        assertNull(store.latestEventPayload(null, "context_window"));
    }

    @Test
    void 内存版取最后一条() {
        SessionStore store = new InMemorySessionStore();
        store.create("s1", "/tmp", "m");
        store.create("s2", "/tmp", "m");
        assertSemantics(store);
    }

    @Test
    void sqlite版取最后一条且重开库仍可读() {
        Path db = dir.resolve("event.db");
        try (SqliteSessionStore store = new SqliteSessionStore(db)) {
            store.create("s1", "/tmp", "m");
            store.create("s2", "/tmp", "m");
            assertSemantics(store);

            try (SqliteSessionStore reopened = new SqliteSessionStore(db)) {
                assertEquals("{\"used\":260000}", reopened.latestEventPayload("s1", "context_window"),
                        "重启后页面刷新仍要能读回上下文快照");
            }
        }
    }

    @Test
    void 前缀相同的类型不误命中() {
        // InMemory 版按 "type + \t" 前缀匹配：context_window 与 context_window_v2 不能互相串。
        SessionStore store = new InMemorySessionStore();
        store.create("s1", "/tmp", "m");
        store.appendEvent("s1", "context_window", "{\"a\":1}");
        store.appendEvent("s1", "context_window_v2", "{\"b\":2}");
        assertEquals("{\"a\":1}", store.latestEventPayload("s1", "context_window"));
        assertEquals("{\"b\":2}", store.latestEventPayload("s1", "context_window_v2"));
    }
}
