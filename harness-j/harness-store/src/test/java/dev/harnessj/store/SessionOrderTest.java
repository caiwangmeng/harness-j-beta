package dev.harnessj.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 会话自定义顺序（侧栏拖拽）：内存/SQLite 双实现语义一致，且落盘后重开库不丢。
 *
 * <p>要守住的是一件事：<b>排序键必须与 updated 解耦</b>。旧行为是 listSessions 按
 * {@code updated DESC}，于是任何一次输出/改名都会把会话顶到列表第一行，用户拖好的顺序当场作废
 * ——这正是拖拽排序要修的病。所以这里显式制造"排序后又产生新输出"的场景来验它没被冲掉。
 */
class SessionOrderTest {

    @TempDir
    Path dir;

    private static List<String> ids(List<Session> ss) {
        return ss.stream().map(Session::id).collect(Collectors.toList());
    }

    @Test
    void 新建会话默认落在列表顶部() {
        for (SessionStore store : List.of(new InMemorySessionStore(), sqlite())) {
            store.create("a", "/tmp", "m");
            store.create("b", "/tmp", "m");
            store.create("c", "/tmp", "m");
            assertEquals(List.of("c", "b", "a"), ids(store.listSessions()),
                    "刚建的会话必须立刻可见（置顶），否则用户找不到它");
        }
    }

    @Test
    void 拖拽后顺序固定且不受新输出影响() {
        for (SessionStore store : List.of(new InMemorySessionStore(), sqlite())) {
            store.create("a", "/tmp", "m");
            store.create("b", "/tmp", "m");
            store.create("c", "/tmp", "m");
            // 用户把顺序拖成 a / c / b
            store.setOrders(List.of("a", "c", "b"));
            assertEquals(List.of("a", "c", "b"), ids(store.listSessions()));

            // 关键回归点：b 跑了一轮（token/轮次/updated 全部变化），不得把它顶回第一行
            store.addUsage("b", 0.01d, 100, 10, 1, 50);
            store.addTurns("b", 1);
            assertEquals(List.of("a", "c", "b"), ids(store.listSessions()),
                    "排序键必须与 updated 解耦：有新输出不得自动置顶");

            // 改名同样不得打乱顺序
            store.setTitle("c", "重构存储层");
            assertEquals(List.of("a", "c", "b"), ids(store.listSessions()));
        }
    }

    @Test
    void 部分提交只改列出的会话其余保序() {
        SessionStore store = new InMemorySessionStore();
        store.create("a", "/tmp", "m");
        store.create("b", "/tmp", "m");
        store.create("c", "/tmp", "m");
        store.setOrders(List.of("c", "b", "a"));
        // 只提交 a、b（页面此刻只渲染出这两条的极端情形）：未列出的 c 保持原来的相对位
        store.setOrders(List.of("b", "a"));
        assertEquals(List.of("b", "a", "c"), ids(store.listSessions()));
    }

    @Test
    void 空提交视为无效调用不得清空顺序() {
        SessionStore store = new InMemorySessionStore();
        store.create("a", "/tmp", "m");
        store.create("b", "/tmp", "m");
        store.setOrders(List.of("b", "a"));
        store.setOrders(List.of());
        store.setOrders(null);
        assertEquals(List.of("b", "a"), ids(store.listSessions()), "空提交必须被忽略而不是重置全表");
    }

    @Test
    void sqlite落盘且重开库不丢() {
        Path db = dir.resolve("order.db");
        try (SqliteSessionStore store = new SqliteSessionStore(db)) {
            store.create("a", "/tmp", "m");
            store.create("b", "/tmp", "m");
            store.create("c", "/tmp", "m");
            store.setOrders(List.of("b", "c", "a"));
            assertEquals(List.of("b", "c", "a"), ids(store.listSessions()));
        }
        try (SqliteSessionStore reopened = new SqliteSessionStore(db)) {
            assertEquals(List.of("b", "c", "a"), ids(reopened.listSessions()), "重启仍按用户拖出来的顺序");

            // 重开后新建的会话仍然置顶：ord 取 MIN-1，不会被已有序号压到列表底部
            reopened.create("d", "/tmp", "m");
            assertEquals(List.of("d", "b", "c", "a"), ids(reopened.listSessions()));
        }
    }

    @Test
    void 删除会话不留下该id的顺序残留() {
        SessionStore store = new InMemorySessionStore();
        store.create("a", "/tmp", "m");
        store.create("b", "/tmp", "m");
        store.setOrders(List.of("b", "a"));
        assertTrue(store.deleteSession("b"));
        assertEquals(List.of("a"), ids(store.listSessions()));

        // 同名重建：不能继承上一个会话被删掉的序位（那会让新建的会话莫名落在列表底部）
        store.create("b", "/tmp", "m");
        assertEquals(List.of("b", "a"), ids(store.listSessions()), "重建的会话应回到顶部");
    }

    @Test
    void 从未拖过顺序的库也能正常列出() {
        Path db = dir.resolve("fresh.db");
        try (SqliteSessionStore store = new SqliteSessionStore(db)) {
            store.create("a", "/tmp", "m");
            store.create("b", "/tmp", "m");
            List<Session> all = store.listSessions();
            assertEquals(2, all.size());
            assertFalse(ids(all).contains(null));
        }
    }

    private SqliteSessionStore sqlite() {
        return new SqliteSessionStore(dir.resolve("order-" + System.nanoTime() + ".db"));
    }
}
