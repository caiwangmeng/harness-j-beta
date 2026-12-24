package dev.harnessj.store;

import dev.harnessj.schema.Ids;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.Part;
import dev.harnessj.schema.Seq;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 分页游标查询（{@code pageMessages}/{@code lastSeq}/{@code messageCount}）—— 历史分页的后端地基。
 * [历史分页方案 §3.2 / §5 步骤 1]
 *
 * <p>这里断言的语义前端全依赖：升序、严格小于游标、空会话不炸、以及「lastSeq 是最后已存在的一条
 * 而不是下一条」。最后一条尤其致命——早期草案把 {@code nextSeq()} 当 {@code lastSeq()} 用，
 * 游标偏 1 会让首屏永远少渲染最新那条消息（表现为"刷新后最后一段回答丢了"）。
 */
class PageMessagesTest {

    @TempDir
    Path dir;

    /**
     * 两实现共用同一套断言：SQLite 是线上真身，InMemory 是测试/降级装配，语义不一致的话
     * 「测试全绿但线上翻页错乱」根本查不出来。
     */
    private static void assertSemantics(SessionStore store) {
        // ---------- 空会话 ----------
        assertEquals(0, store.lastSeq("empty"), "空会话游标必须是 0");
        assertEquals(0, store.messageCount("empty"));
        assertTrue(store.pageMessages("empty", 0, 10).isEmpty(), "空会话返回空列表而不是 null/抛异常");
        assertTrue(store.pageMessages("no-such-session", 0, 10).isEmpty(), "不存在的会话同样返回空");
        assertTrue(store.pageMessages("empty", -5, 0).isEmpty(), "limit<=0 直接空页（不查库）");

        // ---------- 造 7 条：3 轮（USER/ASSISTANT 交替），夹 1 条 observation 与 1 条 SYSTEM ----------
        store.appendMessage("s1", Message.user("u1", "问题一"));                 // seq 1
        store.appendMessage("s1", Message.assistant("a1"));                      // seq 2
        store.appendMessage("s1", Message.observation("o1", "call_1", "结果"));   // seq 3（Role=USER 但不算轮）
        store.appendMessage("s1", Message.user("u2", "问题二"));                 // seq 4
        store.appendMessage("s1", Message.system("sy", "系统"));                  // seq 5
        store.appendMessage("s1", Message.user("u3", "问题三"));                 // seq 6
        store.appendMessage("s1", Message.assistant("a3"));                      // seq 7

        assertEquals(7, store.lastSeq("s1"), "lastSeq = 最后已存在的一条，不是下一条");
        assertEquals(7, store.messageCount("s1"));
        assertEquals(3, turnCountOf(store, "s1"), "轮数按 USER 且非 observation 计（u1/u2/u3 = 3）");

        // ---------- before<=0：从最新往前 ----------
        List<Seq> tail = store.pageMessages("s1", 0, 3);
        assertEquals(List.of(5L, 6L, 7L), seqs(tail), "必须升序返回，调用方才能顺序渲染");
        assertEquals(List.of(5L, 6L, 7L), seqs(store.pageMessages("s1", -1, 3)), "负游标等价于 0");

        // ---------- 严格小于游标 ----------
        assertEquals(List.of(1L, 2L, 3L), seqs(store.pageMessages("s1", 4, 3)),
                "before=4 必须从 3 开始（严格小于，否则相邻两页首条重复）");
        assertEquals(List.of(4L, 5L, 6L), seqs(store.pageMessages("s1", 7, 3)));

        // ---------- limit 大于总数 ----------
        assertEquals(List.of(1L, 2L, 3L, 4L, 5L, 6L, 7L), seqs(store.pageMessages("s1", 0, 999)));

        // ---------- 游标越界 / 已到库底 ----------
        assertEquals(List.of(1L, 2L), seqs(store.pageMessages("s1", 3, 99)));
        assertTrue(store.pageMessages("s1", 1, 10).isEmpty(), "before=1 时库里没有更早的消息，返回空页");
        assertEquals(List.of(2L), seqs(store.pageMessages("s1", 3, 1)), "从游标往前只取 1 条");
        assertTrue(store.pageMessages("s1", 100, 5).size() == 5, "游标超出最大 seq 等价于从最新取");

        // ---------- 会话隔离 ----------
        store.appendMessage("s2", Message.user("x1", "另一个会话"));
        assertEquals(1, store.lastSeq("s2"), "游标是会话内的，不得跨会话串号");
        assertEquals(List.of(1L), seqs(store.pageMessages("s2", 0, 5)));
    }

    private static List<Long> seqs(List<Seq> rows) {
        return rows.stream().map(Seq::value).toList();
    }

    /** 走接口默认实现前的兜底：turnCount 可能因老库无 JSON1 而退回遍历，两版口径必须一致。 */
    private static int turnCountOf(SessionStore store, String sid) {
        return store.turnCount(sid);
    }

    @Test
    void 内存版游标语义() {
        SessionStore store = new InMemorySessionStore();
        store.create("empty", "/tmp", "m");
        store.create("s1", "/tmp", "m");
        store.create("s2", "/tmp", "m");
        assertSemantics(store);
    }

    @Test
    void sqlite版游标语义且重开库仍一致() {
        Path db = dir.resolve("page.db");
        try (SqliteSessionStore store = new SqliteSessionStore(db)) {
            store.create("empty", "/tmp", "m");
            store.create("s1", "/tmp", "m");
            store.create("s2", "/tmp", "m");
            assertSemantics(store);

            try (SqliteSessionStore reopened = new SqliteSessionStore(db)) {
                assertEquals(List.of(5L, 6L, 7L), seqs(reopened.pageMessages("s1", 0, 3)),
                        "重开库后游标必须一致（页面刷新就翻页错乱是不可接受的）");
                assertEquals(7, reopened.lastSeq("s1"));
                assertEquals(3, reopened.turnCount("s1"));
            }
        }
    }

    @Test
    void 轮数口径是渲染轨且SQL与Java两路一致() {
        // turnCount 走 JSON1，Seq.renderTurn 走 Java 对象：两条路径判出的轮数必须相等，
        // 否则前端「已加载 X / Y 轮」会自相矛盾（回退路径给老库无 JSON1 用）。
        // 口径是<b>渲染轨</b>（引擎注入不算轮），刻意不等于 UI 轨 Seq.turnStart()：
        // 那个数进的是页面两处"总轮数"，必须等于前端实际画出的 .wrap.turn 数。
        Path db = dir.resolve("turn.db");
        try (SqliteSessionStore store = new SqliteSessionStore(db)) {
            store.create("s1", "/tmp", "m");
            store.appendMessage("s1", Message.user("u1", "一"));
            store.appendMessage("s1", Message.observation("o1", "c1", "x"));
            store.appendMessage("s1", Message.assistant("a1"));
            store.appendMessage("s1", Message.user("u2", "二"));
            store.appendMessage("s1", Message.system("sy", "s"));

            List<Seq> all = store.pageMessages("s1", 0, 100);
            int viaSql = store.turnCount("s1");
            int viaJava = (int) all.stream().filter(Seq::renderTurn).count();
            assertEquals(2, viaSql, "observation 与 SYSTEM 都不算轮起点");
            assertEquals(viaJava, viaSql, "SQL 主路径与 Java 判据必须一致");
            assertEquals(all.stream().filter(Seq::turnStart).count(), viaSql,
                    "无注入时渲染轨与 UI 轨相等（下面那步才让它俩分家）");

            // 注入伪轮：UI 轨算一轮、渲染轨不算 —— turnCount 必须跟着渲染轨走
            store.appendMessage("s1", Message.engineUser("e1", "[harness-j 防死循环提醒] 别再重试"));
            store.appendMessage("s1", Message.assistant("a2"));
            int uiTrack = (int) store.pageMessages("s1", 0, 100).stream().filter(Seq::turnStart).count();
            assertEquals(3, uiTrack, "UI 轨仍把注入算成轮（切页游标依赖它，勿动）");
            assertEquals(2, store.turnCount("s1"), "总轮数必须剔掉注入，否则与速览条目数打架");
            // 内存版同判据：两版 store 轮数不一致，测试与页面都会错乱
            SessionStore mem = new InMemorySessionStore();
            mem.create("s1", "/tmp", "m");
            for (Seq s : store.pageMessages("s1", 0, 100)) mem.appendMessage("s1", s.message());
            assertEquals(store.turnCount("s1"), mem.turnCount("s1"), "sqlite 与内存版口径必须相同");
        }
    }

    @Test
    void 老库无origin的synthetic行不算轮() {
        // origin 是后加的分量：老库压缩 marker 只有 synthetic=true。isEngineAuthored 刻意不看
        // synthetic（服务压缩轨），所以这里靠 isRenderTurn 的 synthetic 分支兜住 —— SQL 与
        // Java 两路都必须判"不算轮"，这正是两路最容易分家的一种数据。
        Message legacy = new Message("m0", Message.Role.USER, null,
                List.of(new Part.Text("What did we do so far?", true)), null, null, false, 0L);
        assertFalse(legacy.isEngineAuthored(), "压缩轨不看 synthetic（该行为不改）");
        assertTrue(legacy.isHumanTurn(), "所以 isHumanTurn 会把它算成真人轮 —— 渲染轨不能用它的");
        assertFalse(legacy.isRenderTurn(), "渲染轨看 synthetic：整段 synthetic 不是提问");
        SessionStore mem = new InMemorySessionStore();
        mem.create("s1", "/tmp", "m");
        mem.appendMessage("s1", Message.user("u1", "真提问"));
        mem.appendMessage("s1", legacy);
        assertEquals(1, mem.turnCount("s1"), "注入行不占总数");
        // 掺了真人那句就仍是轮（every 语义，与前端 isEngineInject 同判据）
        Message mixed = new Message("m1", Message.Role.USER, null,
                List.of(new Part.Text("我补一句", false, Part.Origin.HUMAN),
                        new Part.Text("引擎尾注", true, Part.Origin.ENGINE)), null, null, false, 0L);
        assertTrue(mixed.isRenderTurn());
    }

    @Test
    void 空会话与不存在会话的turn计数为零() {
        SessionStore mem = new InMemorySessionStore();
        mem.create("s1", "/tmp", "m");
        assertEquals(0, mem.turnCount("s1"));
        assertEquals(0, mem.turnCount("ghost"));

        try (SqliteSessionStore sqlite = new SqliteSessionStore(dir.resolve("zero.db"))) {
            sqlite.create("s1", "/tmp", "m");
            assertEquals(0, sqlite.turnCount("s1"));
            assertEquals(0, sqlite.turnCount("ghost"));
            assertEquals(0, sqlite.messageCount("ghost"));
            assertEquals(0, sqlite.lastSeq("ghost"));
        }
    }

    @Test
    void 游标查询必须走msg_sid索引() throws Exception {
        // 长会话（几千条消息）若退化成全表扫 + 临时 B-tree 排序，/api/history 本身就会成为
        // 新的卡顿源——这条断言是"分页确实省了服务端"的唯一硬证据。
        // 直接在同一个库文件上跑 EXPLAIN QUERY PLAN，避免为测试在生产类上开一个只读调试方法。
        Path db = dir.resolve("plan.db");
        try (SqliteSessionStore store = new SqliteSessionStore(db)) {
            store.create("s1", "/tmp", "m");
            for (int i = 1; i <= 500; i++) {
                store.appendMessage("s1", i % 2 == 1 ? Message.user(Ids.next(), "q" + i) : Message.assistant(Ids.next()));
            }
        }
        Class.forName("org.sqlite.JDBC");
        StringBuilder plan = new StringBuilder();
        // 必须是<b>参数化</b>的原句：线上是 `(? <= 0 OR seq < ?)`，SQLite 无法常量折叠才会保留 OR 分支；
        // 测试里若写成字面量 `0 <= 0`，优化器直接剪掉整个条件，验的就不是线上执行计划了。
        try (java.sql.Connection c = java.sql.DriverManager.getConnection("jdbc:sqlite:" + db);
             java.sql.PreparedStatement ps = c.prepareStatement("EXPLAIN QUERY PLAN"
                     + " SELECT seq,data FROM message WHERE session_id=? AND (? <= 0 OR seq < ?)"
                     + " ORDER BY seq DESC LIMIT ?")) {
            ps.setString(1, "s1");
            ps.setLong(2, 0);
            ps.setLong(3, 0);
            ps.setInt(4, 240);
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                while (rs.next()) plan.append(rs.getString("detail")).append('\n');
            }
        }
        String p = plan.toString();
        // EQP 不会把 LIMIT 子句写进 detail，所以"没捞全量"这件事由两个可见事实反推：
        // ① 吃到 msg_sid 索引；② 没有 USE TEMP B-TREE（说明 ORDER BY seq DESC 直接沿索引序走，
        // 一旦要建临时树，SQLite 必须先物化全部匹配行，LIMIT 就失去意义）。
        assertTrue(p.contains("msg_sid"), "未命中 msg_sid(session_id,seq) 索引，查询计划=" + p);
        assertFalse(p.contains("USE TEMP B-TREE"),
                "出现临时 B-tree = 排序没吃到索引序（会先物化全量），长会话必然慢，计划=" + p);
    }

    @Test
    void 游标连续翻页不重不漏() {
        // 模拟前端 §4.3 的翻页循环：before = 上一页的 oldest，一路翻到空。
        // 若游标偏 1（nextSeq 当 lastSeq 用）或不是严格小于，这里必然出现重复或空洞。
        SessionStore store = new InMemorySessionStore();
        store.create("s1", "/tmp", "m");
        for (int i = 1; i <= 20; i++) {
            store.appendMessage("s1", Message.user(Ids.next(), "q" + i));
            store.appendMessage("s1", Message.assistant(Ids.next()));
        }
        long before = store.lastSeq("s1") + 1;   // 首页用 0 也行，这里故意用"最新之后"验证 clamp
        java.util.List<Long> seen = new java.util.ArrayList<>();
        for (int page = 0; page < 30; page++) {
            List<Seq> rows = store.pageMessages("s1", before, 6);
            if (rows.isEmpty()) break;
            for (Seq s : rows) assertTrue(seen.add(s.value()), "游标重复命中 seq=" + s.value());
            before = rows.get(0).value();
        }
        assertEquals(40, seen.size(), "20 轮 × 2 条必须全部翻到，实际=" + seen.size());
        assertEquals(1, seen.stream().mapToLong(Long::longValue).min().orElse(-1), "最小的游标必须翻到");
    }
}
