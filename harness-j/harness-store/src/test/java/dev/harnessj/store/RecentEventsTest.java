package dev.harnessj.store;

import dev.harnessj.common.StoreDefaults;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 事件日志的批量读回（{@code recentEventPayloads}）—— 计时汇总（本会话累计耗时、最慢一次调用）
 * 全靠它，所以语义必须是「最近 N 条 + 按写入序升序」，两种 store 实现一字不差。
 *
 * <p>刻意与 {@link LatestEventTest} 分开：那个管"最后一条"（当前状态投影），这个管"最近多条"
 * （累计与分布）。两条路径的排序方向相反，混在一个测试里最容易把 reverse 写错而测不出来。
 */
class RecentEventsTest {

    @TempDir
    Path dir;

    private static void assertSemantics(SessionStore store) {
        assertTrue(store.recentEventPayloads("s1", "tool_timing", 10).isEmpty(),
                "没写过必须返回空表而不是 null（调用方直接遍历）");
        assertTrue(store.recentEventPayloads(null, "tool_timing", 10).isEmpty());
        assertTrue(store.recentEventPayloads("s1", null, 10).isEmpty());
        assertTrue(store.recentEventPayloads("s1", "tool_timing", 0).isEmpty(),
                "limit<=0 视为不取，绝不能退化成全表扫");

        for (int i = 1; i <= 5; i++) {
            store.appendEvent("s1", "tool_timing", "{\"n\":" + i + "}");
            store.appendEvent("s1", "run_timing", "{\"n\":" + (100 + i) + "}");
        }
        store.appendEvent("s2", "tool_timing", "{\"n\":9}");

        // 升序（写入序）：调用方要按顺序累加/求最大，倒序返回会让"取最近 N 条"变成"取最早 N 条"
        assertEquals(List.of("{\"n\":1}", "{\"n\":2}", "{\"n\":3}", "{\"n\":4}", "{\"n\":5}"),
                store.recentEventPayloads("s1", "tool_timing", 10),
                "必须按写入序升序返回，实际=" + store.recentEventPayloads("s1", "tool_timing", 10));
        // 取最近 N 条 = 尾部 N 条（不是头部！）
        assertEquals(List.of("{\"n\":4}", "{\"n\":5}"), store.recentEventPayloads("s1", "tool_timing", 2));
        // type 隔离：同会话不同类型不得互串
        // 同样是尾部 2 条（104/105）：两种实现这里给出了一致的答案，正是本测试要守的等价性
        assertEquals(List.of("{\"n\":104}", "{\"n\":105}"), store.recentEventPayloads("s1", "run_timing", 2));
        // 会话隔离
        assertEquals(List.of("{\"n\":9}"), store.recentEventPayloads("s2", "tool_timing", 5));
        assertEquals(5, store.recentEventPayloads("s1", "tool_timing", 999).size(),
                "超量请求只回实际条数，不补空");
    }

    @Test
    void 内存版批量读回() {
        SessionStore store = new InMemorySessionStore();
        store.create("s1", "/tmp", "m");
        store.create("s2", "/tmp", "m");
        assertSemantics(store);
    }

    @Test
    void sqlite版批量读回且重开库仍有序() {
        Path db = dir.resolve("timing.db");
        try (SqliteSessionStore store = new SqliteSessionStore(db)) {
            store.create("s1", "/tmp", "m");
            store.create("s2", "/tmp", "m");
            assertSemantics(store);
        }
        // 重开库：seq 单调性与排序必须照旧（页面刷新/进程重启后仍要能算出累计耗时）
        try (SqliteSessionStore reopened = new SqliteSessionStore(db)) {
            assertEquals(List.of("{\"n\":4}", "{\"n\":5}"), reopened.recentEventPayloads("s1", "tool_timing", 2));
            assertEquals(5, reopened.recentEventPayloads("s1", "tool_timing", 10).size());
        }
    }

    @Test
    void 上限收敛防止全表扫() {
        // 长会话的 event 表是几十万行量级，limit 传超大值必须被收敛到硬上限，
        // 否则一次 /api/timing 就能把 HTTP 线程和 SQLite 写锁一起按住。
        SessionStore store = new InMemorySessionStore();
        store.create("s1", "/tmp", "m");
        int total = StoreDefaults.DEF_EVENT_SCAN_MAX + 50;
        for (int i = 0; i < total; i++) store.appendEvent("s1", "tool_timing", "{\"n\":" + i + "}");
        List<String> got = store.recentEventPayloads("s1", "tool_timing", Integer.MAX_VALUE);
        assertEquals(StoreDefaults.DEF_EVENT_SCAN_MAX, got.size(),
                "必须收敛到 DEF_EVENT_SCAN_MAX，实得=" + got.size());
        // 收敛留下的必须是"最近"那批，而不是最早那批（取错端就会永远看不到最新一轮的耗时）
        assertEquals("{\"n\":" + (total - 1) + "}", got.get(got.size() - 1),
                "最后一条应是最新写入的那条");
        assertEquals("{\"n\":" + (total - StoreDefaults.DEF_EVENT_SCAN_MAX) + "}", got.get(0));
    }

    @Test
    void 前缀相同的类型不误命中() {
        // InMemory 按 "type + \t" 前缀匹配：tool_timing 与 tool_timing_v2 不能互相串
        SessionStore store = new InMemorySessionStore();
        store.create("s1", "/tmp", "m");
        store.appendEvent("s1", "tool_timing", "{\"a\":1}");
        store.appendEvent("s1", "tool_timing_v2", "{\"b\":2}");
        assertEquals(List.of("{\"a\":1}"), store.recentEventPayloads("s1", "tool_timing", 5));
        assertEquals(List.of("{\"b\":2}"), store.recentEventPayloads("s1", "tool_timing_v2", 5));
    }
}
