package dev.harnessj.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 动态 Tokenizer 累计态（S_t,S_c）落 session meta：内存/SQLite 双实现语义一致，重启（重开库）不丢。
 */
class RatioStateTest {

    @TempDir
    Path dir;

    @Test
    void 内存版读写往返() {
        SessionStore store = new InMemorySessionStore();
        store.create("s1", "/tmp", "m");
        assertNull(store.loadRatioState("s1"), "未采样过返回 null → 调用方冷启动");

        store.saveRatioState("s1", 20_272, 55_368);
        assertArrayEquals(new double[]{20_272, 55_368}, store.loadRatioState("s1"));
    }

    @Test
    void sqlite落盘且重开库不回落() {
        Path db = dir.resolve("ratio.db");
        try (SqliteSessionStore store = new SqliteSessionStore(db)) {
            store.create("s1", "/tmp", "m");
            assertNull(store.loadRatioState("s1"));

            store.saveRatioState("s1", 8_750, 19_000);
            assertArrayEquals(new double[]{8_750, 19_000}, store.loadRatioState("s1"));

            // 模拟重启：换连接读同一库
            try (SqliteSessionStore reopened = new SqliteSessionStore(db)) {
                double[] st = reopened.loadRatioState("s1");
                assertNotNull(st, "重启不回落冷启动");
                assertEquals(0.461, st[0] / st[1], 0.001);
            }
        }
    }
}
