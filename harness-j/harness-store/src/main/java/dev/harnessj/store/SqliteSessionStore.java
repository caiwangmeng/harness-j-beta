package dev.harnessj.store;

import dev.harnessj.common.StoreDefaults;
import dev.harnessj.schema.Ids;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.MessageJson;
import dev.harnessj.schema.Part;
import dev.harnessj.schema.Seq;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * SQLite(WAL) 事件溯源版 SessionStore —— 持久化优先的真身。[JC F-23][OC core/session/{sql,projector,event}.ts]
 *
 * <p>表：session/message(投影,data JSON)/event(append-only, per-session seq)/task/grant/todo。
 * 写路径：改投影 + 同事务写 event 行；读路径全走投影。单连接 + synchronized 写者串行（等效单写者队列）。
 */
public final class SqliteSessionStore implements SessionStore, AutoCloseable {

    private static final dev.harnessj.log.Log log = dev.harnessj.log.Logs.get(SqliteSessionStore.class);

    private final Connection db;
    /**
     * 是否已关库。两条收尾路径（{@code FlushCoordinator} 的 checkpoint 步骤与 {@code onClose}）
     * 都会走 {@link #close()}，SQLite 对已关连接再 close 虽不报错，但 {@link #checkpoint} 会抛
     * —— 不置这个位，正常退出稳定刷一条误导性的 WARN。
     */
    private volatile boolean closed;
    /** 库文件路径（构造时给）：只为算 {@code -wal} 边文件多大，checkpoint 的日志要靠它。 */
    private final Path dbFile;

    public SqliteSessionStore(Path file) {
        this.dbFile = file;
        try {
            Files.createDirectories(file.getParent());
            try {
                Class.forName("org.sqlite.JDBC");
            } catch (ClassNotFoundException ignore) {
            }
            this.db = DriverManager.getConnection("jdbc:sqlite:" + file);
            try (Statement st = db.createStatement()) {
                st.execute("PRAGMA journal_mode=WAL");
                st.execute("PRAGMA busy_timeout=" + StoreDefaults.DEF_SQLITE_BUSY_TIMEOUT_MS);
                st.execute("PRAGMA foreign_keys=ON");
                // ord = 用户在侧栏拖拽出来的位置（越小越靠上）。它独立于 updated，
                // 会话"有新输出"因此不会再把自己顶回列表第一行。
                st.execute("""
                        CREATE TABLE IF NOT EXISTS session(
                          id TEXT PRIMARY KEY, workdir TEXT, model TEXT, title TEXT,
                          turns INTEGER DEFAULT 0,
                          cost REAL DEFAULT 0, tin INTEGER DEFAULT 0, tout INTEGER DEFAULT 0,
                          cache_r INTEGER DEFAULT 0, cache_w INTEGER DEFAULT 0,
                          ord INTEGER,
                          created INTEGER, updated INTEGER)""");
                st.execute("""
                        CREATE TABLE IF NOT EXISTS message(
                          id TEXT PRIMARY KEY, session_id TEXT NOT NULL, seq INTEGER NOT NULL,
                          data TEXT NOT NULL)""");
                st.execute("CREATE INDEX IF NOT EXISTS msg_sid ON message(session_id, seq)");
                st.execute("""
                        CREATE TABLE IF NOT EXISTS event(
                          seq INTEGER PRIMARY KEY AUTOINCREMENT, session_id TEXT, type TEXT,
                          payload TEXT, ts INTEGER)""");
                // 只读回"某类事件最后一条"（/api/stats 的上下文快照）靠它，否则长会话要全表扫。
                st.execute("CREATE INDEX IF NOT EXISTS event_sid_type ON event(session_id, type, seq)");
                st.execute("""
                        CREATE TABLE IF NOT EXISTS task(
                          id TEXT PRIMARY KEY, session_id TEXT, data TEXT NOT NULL)""");
                // 主键即去重保障：旧库是裸 (tool,pattern) 两列、saveGrant 无脑 INSERT，
                // 实测 68 行里只有 5 种唯一值（bash/cd * 重复 36 次）——每次点"总是允许"
                // 都追加一行，loadGrants 再把重复项全部灌进 overrides 白白膨胀。
                st.execute("CREATE TABLE IF NOT EXISTS grant_row("
                        + "tool TEXT NOT NULL, pattern TEXT NOT NULL, PRIMARY KEY(tool,pattern))");
                st.execute("CREATE TABLE IF NOT EXISTS todo(session_id TEXT PRIMARY KEY, data TEXT NOT NULL)");
                migrate(st);
                dedupeGrants(st);
            }
        } catch (Exception e) {
            throw new IllegalStateException("sqlite init failed", e);
        }
    }

    /**
     * 老库补列：session.turns（轮次）+ cache_r/cache_w（缓存分档）+ ord（侧栏自定义顺序），
     * 并按新列各跑一次对应的回填。
     *
     * <p>回填必须按列分开触发：backfill 是对 message 表做 json_extract 全表聚合的贵操作，
     * 若只因为加了 ord 就重跑一遍，等于每次升级结构都在启动路径上扫全库（纯浪费）。
     */
    private static void migrate(Statement st) throws java.sql.SQLException {
        List<String> cols = new ArrayList<>();
        try (ResultSet rs = st.executeQuery("PRAGMA table_info(session)")) {
            while (rs.next()) cols.add(rs.getString("name"));
        }
        boolean usageCols = false;
        boolean ordCol = false;
        for (String[] col : new String[][]{{"turns", "INTEGER DEFAULT 0"},
                {"cache_r", "INTEGER DEFAULT 0"}, {"cache_w", "INTEGER DEFAULT 0"},
                // 动态 Tokenizer 累计态（S_t, S_c）：0 = 从未采样，读回时转 null 走冷启动。
                {"ratio_st", "REAL DEFAULT 0"}, {"ratio_sc", "REAL DEFAULT 0"}}) {
            if (!cols.contains(col[0])) {
                st.execute("ALTER TABLE session ADD COLUMN " + col[0] + " " + col[1]);
                usageCols = true;
            }
        }
        // 侧栏自定义顺序：NULL = 从未拖过；非空 = 用户指定的位置（下标越小越靠上）。
        // 刻意不给 DEFAULT 0 —— 新会话靠"比当前最小值再小 1"落到列表顶部，
        // 缺省值必须能与这些真实序号区分开（见 create 里的 MIN(ord) 写法）。
        if (!cols.contains("ord")) {
            st.execute("ALTER TABLE session ADD COLUMN ord INTEGER");
            ordCol = true;
        }
        if (usageCols) backfill(st);
        if (ordCol) seedOrders(st);
    }

    /**
     * 给老库补 {@code ord}：按"最近更新在前"落一次快照，让升级后的侧栏顺序与用户此前看到的
     * 完全一致，再从此固定下来（否则加列后全是 NULL，列表会突然变成创建序，像丢了会话）。
     *
     * <p>只在 ord 列首次出现时跑一次（migrate 里按列触发）。失败只 warn —— 排序键缺省
     * 不影响任何数据读写，顶多是顺序回到创建序。
     */
    private static void seedOrders(Statement st) {
        try {
            // row_number() 窗口函数：SQLite 3.25+ 支持（本工程 3.45）。按 updated 倒序编号，
            // 与旧版 listSessions 的 ORDER BY updated DESC 同口径。
            st.execute("CREATE TEMP TABLE IF NOT EXISTS ord_seed AS "
                    + "SELECT id, row_number() OVER (ORDER BY updated DESC, created DESC, id) rn FROM session");
            st.execute("UPDATE session SET ord = "
                    + "(SELECT rn FROM ord_seed WHERE ord_seed.id = session.id) WHERE ord IS NULL");
            st.execute("DROP TABLE IF EXISTS ord_seed");
        } catch (Exception legacy) {
            log.warn("session.ord 初始化失败（会话列表退回创建时间序）：{}", String.valueOf(legacy.getMessage()));
        }
    }

    /**
     * grant_row 老库整形：旧表是裸两列无主键，{@code CREATE TABLE IF NOT EXISTS} 不会改它，
     * 于是 saveGrant 每次点"总是允许"都追加一行——实测 68 行仅 5 种唯一值（bash/cd * 重复 36 次），
     * loadGrants 又把这些重复全灌进 permission.overrides，规则集无意义膨胀且重启后更慢。
     *
     * <p>做法：先去重，再判断是否已有主键；没有就重建表搬数据（SQLite 不能 ALTER 加 PK）。
     * 全程失败只 warn——授权表坏在最坏情况也只是重复审批，不该阻断启动。
     */
    private static void dedupeGrants(Statement st) {
        try {
            boolean hasPk = false;
            try (ResultSet rs = st.executeQuery("PRAGMA table_info(grant_row)")) {
                while (rs.next()) {
                    if (rs.getInt("pk") > 0) hasPk = true;
                }
            }
            if (hasPk) {
                // 已是主键表，只需清历史重复（同 (tool,pattern) 语义完全等价，留一行即可）
                st.execute("DELETE FROM grant_row WHERE rowid NOT IN ("
                        + "SELECT MIN(rowid) FROM grant_row GROUP BY tool, pattern)");
                return;
            }
            // 老库无主键：SQLite 不能 ALTER 加 PK。用「建新表→搬去重数据→换名」而非
            // DROP+CREATE，避免中途失败把授权整张丢掉。
            st.execute("CREATE TABLE grant_row_new("
                    + "tool TEXT NOT NULL, pattern TEXT NOT NULL, PRIMARY KEY(tool,pattern))");
            int moved = st.executeUpdate("INSERT OR IGNORE INTO grant_row_new(tool,pattern) "
                    + "SELECT DISTINCT tool, pattern FROM grant_row");
            st.execute("DROP TABLE grant_row");
            st.execute("ALTER TABLE grant_row_new RENAME TO grant_row");
            log.info("grant_row 重建为 (tool,pattern) 主键表：{} 条唯一授权（历史重复行已合并）", moved);
        } catch (Exception bad) {
            log.warn("grant_row 去重/重建失败（不影响启动，最坏情况只是重复审批）: {}", bad.getMessage());
        }
    }

    /**
     * 历史值回填（只在新列刚建出来时跑一次）：
     * 轮次 = assistant 消息数（压缩摘要除外）；token 四档由 message.usage 求和重算——
     * 旧 tin 把缓存读并进了输入，必须拆出来，口径才与「未缓存输入」一致。无 JSON1 即跳过，不阻断启动。
     */
    private static void backfill(Statement st) {
        try {
            st.execute("""
                    UPDATE session SET turns = (
                      SELECT COUNT(*) FROM message m
                       WHERE m.session_id = session.id
                         AND json_extract(m.data, '$.role') = 'ASSISTANT'
                         AND COALESCE(json_extract(m.data, '$.summary'), 0) <> 1)""");
            st.execute("""
                    UPDATE session SET
                      tin     = COALESCE((SELECT SUM(json_extract(m.data,'$.usage.input')) FROM message m WHERE m.session_id = session.id), 0),
                      cache_r = COALESCE((SELECT SUM(json_extract(m.data,'$.usage.cacheRead')) FROM message m WHERE m.session_id = session.id), 0),
                      cache_w = COALESCE((SELECT SUM(json_extract(m.data,'$.usage.cacheWrite')) FROM message m WHERE m.session_id = session.id), 0),
                      tout    = COALESCE((SELECT SUM(json_extract(m.data,'$.usage.output') + COALESCE(json_extract(m.data,'$.usage.reasoning'), 0)) FROM message m WHERE m.session_id = session.id), 0)""");
        } catch (Exception legacy) {
            // 忽略：回填只是锦上添花
        }
    }

    private static Session rowToSession(ResultSet rs) throws java.sql.SQLException {
        return new Session(rs.getString("id"), rs.getString("workdir"), rs.getString("model"),
                rs.getString("title"), rs.getLong("turns"), rs.getDouble("cost"), rs.getLong("tin"),
                rs.getLong("cache_r"), rs.getLong("cache_w"), rs.getLong("tout"),
                java.time.Instant.ofEpochMilli(rs.getLong("created")), java.time.Instant.ofEpochMilli(rs.getLong("updated")));
    }

    @Override
    public synchronized Session create(String id, String workDir, String model) {
        long now = System.currentTimeMillis();
        // OR IGNORE：重复 create 不得清零已累计的 turns/cost/tin/tout。
        // ord = MIN(ord)-1：新会话落在列表顶部（用户刚建的会话必须立刻看见），
        // 但它是"建时就定"的位置，之后不再随输出跳动 —— 这与旧的 ORDER BY updated DESC
        // 有本质区别。库里还没有任何 ord（全新库/seed 失败）时 COALESCE 出 1，首条得 0。
        try (PreparedStatement ps = db.prepareStatement(
                "INSERT OR IGNORE INTO session(id,workdir,model,title,ord,created,updated) "
                        + "SELECT ?,?,?,?,COALESCE((SELECT MIN(ord) FROM session),1)-1,?,?")) {
            ps.setString(1, id);
            ps.setString(2, workDir);
            ps.setString(3, model);
            ps.setString(4, StoreDefaults.DEF_SESSION_TITLE);
            ps.setLong(5, now);
            ps.setLong(6, now);
            ps.executeUpdate();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return Session.create(id, workDir, model);
    }

    @Override
    public Optional<Session> session(String id) {
        try (PreparedStatement ps = db.prepareStatement("SELECT * FROM session WHERE id=?")) {
            ps.setString(1, id);
            ResultSet rs = ps.executeQuery();
            return rs.next() ? Optional.of(rowToSession(rs)) : Optional.empty();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public List<Session> listSessions() {
        List<Session> out = new ArrayList<>();
        // 排序键 = 用户自定义的 ord（小者在上），不再用 updated —— 后者会让"一有输出就置顶"
        // 把侧栏顺序冲掉，正是拖拽排序要解决的问题。
        // ord IS NULL（seedOrders 失败的老库）折算成 Integer.MAX_VALUE 排最后，与内存版的
        // getOrDefault(MAX_VALUE) 严格同口径 —— 两个实现对齐才有"换后端顺序不变"。
        // 同序时退回 created DESC：最近建的在上，不会一夜之间变成创建正序让人以为丢了会话。
        try (Statement st = db.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT * FROM session ORDER BY CASE WHEN ord IS NULL THEN 2147483647 ELSE ord END ASC,"
                        + " created DESC, id ASC")) {
            while (rs.next()) out.add(rowToSession(rs));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return out;
    }

    @Override
    public synchronized void updateSession(Session s) {
        try (PreparedStatement ps = db.prepareStatement(
                "UPDATE session SET title=?,turns=?,cost=?,tin=?,cache_r=?,cache_w=?,tout=?,model=?,updated=? WHERE id=?")) {
            ps.setString(1, s.title());
            ps.setLong(2, s.turns());
            ps.setDouble(3, s.totalCost());
            ps.setLong(4, s.inputTokens());
            ps.setLong(5, s.cacheRead());
            ps.setLong(6, s.cacheWrite());
            ps.setLong(7, s.outputTokens());
            ps.setString(8, s.model());
            ps.setLong(9, System.currentTimeMillis());
            ps.setString(10, s.id());
            ps.executeUpdate();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public synchronized void saveOrders(List<String> orderedIds) {
        if (orderedIds == null || orderedIds.isEmpty()) return;
        // 一个事务写完：中途失败（库锁/进程被杀）不能留下"上半截新序、下半截旧序"的
        // 混合状态——那会让侧栏顺序看起来像随机打乱，比完全不生效更难排查。
        boolean auto = true;
        try {
            auto = db.getAutoCommit();
            db.setAutoCommit(false);
            try (PreparedStatement ps = db.prepareStatement("UPDATE session SET ord=? WHERE id=?")) {
                int i = 1;
                for (String sid : orderedIds) {
                    if (sid == null || sid.isBlank()) continue;
                    ps.setInt(1, i++);
                    ps.setString(2, sid);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            db.commit();
        } catch (Exception e) {
            try {
                db.rollback();
            } catch (Exception ignore) {
            }
            // 排序是纯体验问题，不该抛给 HTTP 线程变成 500：记一条就返回，顺序留旧值。
            log.warn("saveOrders 失败（会话顺序未保存）：{}", String.valueOf(e.getMessage()));
        } finally {
            try {
                db.setAutoCommit(auto);
            } catch (Exception ignore) {
            }
        }
    }

    @Override
    public synchronized boolean deleteSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return false;
        boolean removed = false;
        try {
            db.setAutoCommit(false);
            try (PreparedStatement ps = db.prepareStatement("DELETE FROM session WHERE id=?")) {
                ps.setString(1, sessionId);
                removed = ps.executeUpdate() > 0;
            }
            for (String sql : new String[]{"DELETE FROM message WHERE session_id=?",
                    "DELETE FROM event WHERE session_id=?", "DELETE FROM task WHERE session_id=?",
                    "DELETE FROM todo WHERE session_id=?"}) {
                try (PreparedStatement ps = db.prepareStatement(sql)) {
                    ps.setString(1, sessionId);
                    ps.executeUpdate();
                }
            }
            db.commit();
        } catch (Exception e) {
            try {
                db.rollback();
            } catch (Exception ignore) {
            }
            throw new RuntimeException(e);
        } finally {
            try {
                db.setAutoCommit(true);
            } catch (Exception ignore) {
            }
        }
        return removed;
    }

    @Override
    public synchronized Message appendMessage(String sessionId, Message msg) {
        Message stored = (msg.id() == null || msg.id().isBlank())
                ? new Message(Ids.next(), msg.role(), msg.toolCallId(), msg.parts(), msg.usage(),
                msg.finishReason(), msg.summary(), msg.createdAt())
                : msg;
        try {
            long seq = nextSeq(sessionId);
            try (PreparedStatement ps = db.prepareStatement("INSERT INTO message(id,session_id,seq,data) VALUES(?,?,?,?)")) {
                ps.setString(1, stored.id());
                ps.setString(2, sessionId);
                ps.setLong(3, seq);
                ps.setString(4, MessageJson.toJson(stored));
                ps.executeUpdate();
            }
            logEvent(sessionId, "message.appended", "{\"id\":\"" + stored.id() + "\"}");
            try (PreparedStatement ps = db.prepareStatement("UPDATE session SET updated=? WHERE id=?")) {
                ps.setLong(1, System.currentTimeMillis());
                ps.setString(2, sessionId);
                ps.executeUpdate();
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return stored;
    }

    private long nextSeq(String sessionId) throws java.sql.SQLException {
        try (PreparedStatement ps = db.prepareStatement("SELECT COALESCE(MAX(seq),0)+1 FROM message WHERE session_id=?")) {
            ps.setString(1, sessionId);
            ResultSet rs = ps.executeQuery();
            return rs.next() ? rs.getLong(1) : 1;
        }
    }

    @Override
    public synchronized void replaceMessage(String sessionId, Message msg) {
        try (PreparedStatement ps = db.prepareStatement("UPDATE message SET data=? WHERE id=? AND session_id=?")) {
            ps.setString(1, MessageJson.toJson(msg));
            ps.setString(2, msg.id());
            ps.setString(3, sessionId);
            ps.executeUpdate();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public synchronized void appendPart(String sessionId, String messageId, Part part) {
        messages(sessionId).stream().filter(m -> m.id().equals(messageId)).findFirst().ifPresent(m -> {
            List<Part> ps = new ArrayList<>(m.parts());
            ps.add(part);
            replaceMessage(sessionId, m.withParts(ps));
        });
    }

    @Override
    public synchronized void updateToolState(String sessionId, String messageId, String callId, Part.ToolState state) {
        messages(sessionId).stream().filter(m -> m.id().equals(messageId)).findFirst().ifPresent(m -> {
            List<Part> ps = new ArrayList<>();
            for (Part p : m.parts()) {
                if (p instanceof Part.ToolCallPart tc && tc.callId().equals(callId)) ps.add(tc.withState(state));
                else ps.add(p);
            }
            replaceMessage(sessionId, m.withParts(ps));
        });
    }

    @Override
    public List<Message> messages(String sessionId) {
        List<Message> out = new ArrayList<>();
        try (PreparedStatement ps = db.prepareStatement(
                "SELECT data FROM message WHERE session_id=? ORDER BY seq")) {
            ps.setString(1, sessionId);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) out.add(MessageJson.fromJson(rs.getString(1)));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return out;
    }

    /**
     * 走 msg_sid(session_id,seq) 索引倒扫，取到 limit 条即止——不再全表读。
     * 参数顺序 (session_id, before, before, limit)：{@code (? <= 0 OR seq < ?)} 让"从最新开始"
     * 与"从游标往前"共用一条 SQL，不必分支拼串。
     */
    @Override
    public List<Seq> pageMessages(String sessionId, long beforeSeq, int limit) {
        List<Seq> out = new ArrayList<>();
        if (sessionId == null || limit <= 0) return out;
        long before = Math.max(0, beforeSeq);
        try (PreparedStatement ps = db.prepareStatement(
                "SELECT seq,data FROM message WHERE session_id=? AND (? <= 0 OR seq < ?)"
                        + " ORDER BY seq DESC LIMIT ?")) {
            ps.setString(1, sessionId);
            ps.setLong(2, before);
            ps.setLong(3, before);
            ps.setInt(4, limit);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) out.add(new Seq(rs.getLong(1), MessageJson.fromJson(rs.getString(2))));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        Collections.reverse(out);   // SQL 是 DESC（为了"取最近 limit 条"），对外契约是升序
        return out;
    }

    @Override
    public long lastSeq(String sessionId) {
        if (sessionId == null) return 0;
        // 与 nextSeq() 同源但不同义：这里要"最后已存在的一个"，nextSeq 给的是"下一个"，混用游标会偏 1。
        try (PreparedStatement ps = db.prepareStatement(
                "SELECT COALESCE(MAX(seq),0) FROM message WHERE session_id=?")) {
            ps.setString(1, sessionId);
            ResultSet rs = ps.executeQuery();
            return rs.next() ? rs.getLong(1) : 0;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public int messageCount(String sessionId) {
        if (sessionId == null) return 0;
        try (PreparedStatement ps = db.prepareStatement("SELECT COUNT(*) FROM message WHERE session_id=?")) {
            ps.setString(1, sessionId);
            ResultSet rs = ps.executeQuery();
            return rs.next() ? rs.getInt(1) : 0;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * 轮数走 JSON1 一条索引内计数（与 {@code migrate()} 的回填同一口径）。老库没有 JSON1
     * 就退回游标遍历——O(n) 但只在页面拉历史时发生一次，且不能因为它把整个接口打红。
     *
     * <p><b>口径是「渲染轨」（{@code Message.isRenderTurn()}），不是 UI 轨的 {@code Seq.turnStart()}</b>：
     * 这个数进的是页面两处"总轮数"（{@code /api/history} 与 {@code /api/rail} 的 {@code totalTurns}），
     * 必须等于前端实际画出的 {@code .wrap.turn} 数与速览条目数，否则同一会话并列
     * 「已加载 N / 18 轮」与「共 17 轮」两个总数（实测 web-1797933187331，
     * 见 历史迭代/20261223_速览引擎注入伪轮-实施记录.md）。
     *
     * <p>SQL 里那段 {@code json_each} 与 {@link Message#isRenderTurn()} 的布尔代数<b>逐字同构</b>
     * （实测 3503 行逐条比对，SQL 与 Java 判据零差异）：
     * {@code 没有 text 段 || 存在某个 text 段（非 synthetic 且 origin∉{ENGINE,SUBAGENT}）}。
     * {@code origin} 是后加的分量，老库压缩 marker 只有 {@code synthetic=true}，所以两个维度都得判。
     * 代价实测：726 条的会话 19ms，且只在拉历史/索引时各调一次，不在流式热路径上。
     *
     * <p>切页判据（{@code ServeCommand.cutTurns}）<b>仍用 UI 轨</b>：那是游标推进语义，换成更严的
     * 判据会改变每页装多少内容，连带影响已验收的"首屏 &lt; 300KB"。分子（{@code countTurns}）已同步
     * 到渲染轨，而渲染轨恒为 UI 轨的子集，故「已加载」不可能超过「总共」。
     */
    @Override
    public int turnCount(String sessionId) {
        if (sessionId == null) return 0;
        try (PreparedStatement ps = db.prepareStatement(
                "SELECT COUNT(*) FROM message m WHERE m.session_id=?"
                        + " AND json_extract(m.data,'$.role')='USER'"
                        + " AND json_extract(m.data,'$.toolCallId') IS NULL"
                        + " AND (NOT EXISTS (SELECT 1 FROM json_each(json_extract(m.data,'$.parts')) p"
                        + "                  WHERE json_extract(p.value,'$.k')='text')"
                        + "      OR EXISTS (SELECT 1 FROM json_each(json_extract(m.data,'$.parts')) p"
                        + "                 WHERE json_extract(p.value,'$.k')='text'"
                        + "                   AND COALESCE(json_extract(p.value,'$.synthetic'),0)<>1"
                        + "                   AND COALESCE(json_extract(p.value,'$.origin'),'')"
                        + "                       NOT IN ('ENGINE','SUBAGENT')))")) {
            ps.setString(1, sessionId);
            ResultSet rs = ps.executeQuery();
            return rs.next() ? rs.getInt(1) : 0;
        } catch (Exception noJson1) {
            // 老库无 JSON1：退回全量遍历。O(n) 但只在页面拉历史时发生，且不能因为它把接口打红。
            // 回退路径必须与 SQL 同一判据 —— 两条路径判出不同轮数，前端两处总数就会打架。
            int n = 0;
            for (Message m : messages(sessionId)) if (isRenderTurn(m)) n++;
            return n;
        }
    }

    /**
     * 渲染轨轮起点，与 {@code Seq.renderTurn()} / {@code Message.isRenderTurn()} 同一判据。
     * SQL 主路径与 Java 回退路径两处都要用，故显式命名而不是就地写条件。
     */
    private static boolean isRenderTurn(Message m) {
        return m != null && m.isRenderTurn();
    }

    @Override
    public List<Message> workingMemory(String sessionId) {
        return Projection.workingMemory(messages(sessionId));
    }

    @Override
    public synchronized void enqueueTask(String sessionId, Task task) {
        String id = switch (task) {
            case Task.Compaction c -> c.taskId();
            case Task.Subtask s -> s.taskId();
        };
        try (PreparedStatement ps = db.prepareStatement("INSERT OR REPLACE INTO task(id,session_id,data) VALUES(?,?,?)")) {
            ps.setString(1, id);
            ps.setString(2, sessionId);
            ps.setString(3, task instanceof Task.Compaction c
                    ? "c:" + c.auto() + ":" + c.overflow() + ":" + (c.reason() == null ? "restart" : c.reason())
                    : "s:" + ((Task.Subtask) task).subagentType());
            ps.executeUpdate();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public List<Task> peekTasks(String sessionId) {
        List<Task> out = new ArrayList<>();
        try (PreparedStatement ps = db.prepareStatement("SELECT id,data FROM task WHERE session_id=?")) {
            ps.setString(1, sessionId);
            ResultSet rs = ps.executeQuery();
            while (rs.next()) {
                String id = rs.getString("id");
                String data = rs.getString("data");
                if (data.startsWith("c:")) {
                    String[] f = data.split(":");
                    out.add(new Task.Compaction(id, Boolean.parseBoolean(f[1]),
                            f.length > 2 && Boolean.parseBoolean(f[2]),
                            f.length > 3 && !f[3].isBlank() ? f[3] : "restart"));
                } else {
                    out.add(new Task.Subtask(id, "", "", null));
                }
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return out;
    }

    @Override
    public synchronized void completeTask(String sessionId, String taskId) {
        try (PreparedStatement ps = db.prepareStatement("DELETE FROM task WHERE id=?")) {
            ps.setString(1, taskId);
            ps.executeUpdate();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public synchronized void appendEvent(String sessionId, String type, String payloadJson) {
        logEvent(sessionId, type, payloadJson);
    }

    private void logEvent(String sessionId, String type, String payload) {
        try (PreparedStatement ps = db.prepareStatement(
                "INSERT INTO event(session_id,type,payload,ts) VALUES(?,?,?,?)")) {
            ps.setString(1, sessionId);
            ps.setString(2, type);
            ps.setString(3, payload);
            ps.setLong(4, System.currentTimeMillis());
            ps.executeUpdate();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public String latestEventPayload(String sessionId, String type) {
        if (sessionId == null || type == null) return null;
        try (PreparedStatement ps = db.prepareStatement("SELECT payload FROM event WHERE session_id=? AND type=?"
                + " ORDER BY seq DESC LIMIT 1")) {
            ps.setString(1, sessionId);
            ps.setString(2, type);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public List<String> recentEventPayloads(String sessionId, String type, int limit) {
        if (sessionId == null || type == null || limit <= 0) return List.of();
        int n = Math.min(limit, StoreDefaults.DEF_EVENT_SCAN_MAX);
        List<String> out = new ArrayList<>(n);
        // 倒序取最近 n 条再翻转成升序：ORDER BY seq DESC + LIMIT 能吃到 event_sid_type 索引
        // （(session_id,type,seq)），而"正序全扫后截尾"对长会话是几十万行起步，那才是卡顿源。
        try (PreparedStatement ps = db.prepareStatement("SELECT payload FROM event"
                + " WHERE session_id=? AND type=? ORDER BY seq DESC LIMIT ?")) {
            ps.setString(1, sessionId);
            ps.setString(2, type);
            ps.setInt(3, n);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(rs.getString(1));
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        Collections.reverse(out);
        return out;
    }

    @Override
    public synchronized void addUsage(String sessionId, double cost, long in, long cacheRd, long cacheWr, long out) {
        try (PreparedStatement ps = db.prepareStatement(
                "UPDATE session SET cost=cost+?, tin=tin+?, cache_r=cache_r+?, cache_w=cache_w+?, tout=tout+?, updated=? WHERE id=?")) {
            ps.setDouble(1, cost);
            ps.setLong(2, in);
            ps.setLong(3, cacheRd);
            ps.setLong(4, cacheWr);
            ps.setLong(5, out);
            ps.setLong(6, System.currentTimeMillis());
            ps.setString(7, sessionId);
            ps.executeUpdate();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public synchronized void addTurns(String sessionId, long n) {
        if (n <= 0) return;
        try (PreparedStatement ps = db.prepareStatement(
                "UPDATE session SET turns=turns+?, updated=? WHERE id=?")) {
            ps.setLong(1, n);
            ps.setLong(2, System.currentTimeMillis());
            ps.setString(3, sessionId);
            ps.executeUpdate();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public synchronized void setTitle(String sessionId, String title) {
        try (PreparedStatement ps = db.prepareStatement(
                "UPDATE session SET title=?,updated=? WHERE id=?")) {
            ps.setString(1, title);
            ps.setLong(2, System.currentTimeMillis());
            ps.setString(3, sessionId);
            ps.executeUpdate();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public synchronized void setWorkDir(String sessionId, String workDir) {
        try (PreparedStatement ps = db.prepareStatement(
                "UPDATE session SET workdir=?,updated=? WHERE id=?")) {
            ps.setString(1, workDir);
            ps.setLong(2, System.currentTimeMillis());
            ps.setString(3, sessionId);
            ps.executeUpdate();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public synchronized void saveRatioState(String sessionId, double sTokens, double sChars) {
        try (PreparedStatement ps = db.prepareStatement(
                "UPDATE session SET ratio_st=?, ratio_sc=? WHERE id=?")) {
            ps.setDouble(1, sTokens);
            ps.setDouble(2, sChars);
            ps.setString(3, sessionId);
            ps.executeUpdate();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public double[] loadRatioState(String sessionId) {
        try (PreparedStatement ps = db.prepareStatement(
                "SELECT ratio_st, ratio_sc FROM session WHERE id=?")) {
            ps.setString(1, sessionId);
            ResultSet rs = ps.executeQuery();
            if (!rs.next()) return null;
            double st = rs.getDouble(1);
            double sc = rs.getDouble(2);
            // 0/NULL = 从未采样：返回 null，调用方冷启动。
            return sc <= 0 ? null : new double[]{st, sc};
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public synchronized void saveGrant(String tool, String pattern) {
        // OR IGNORE：(tool,pattern) 是主键，同一授权被重复点"总是允许"时静默跳过，
        // 不再像旧裸 INSERT 那样堆出几十行重复记录。
        try (PreparedStatement ps = db.prepareStatement(
                "INSERT OR IGNORE INTO grant_row(tool,pattern) VALUES(?,?)")) {
            ps.setString(1, tool);
            ps.setString(2, pattern);
            ps.executeUpdate();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public List<String[]> loadGrants() {
        List<String[]> out = new ArrayList<>();
        try (Statement st = db.createStatement(); ResultSet rs = st.executeQuery("SELECT tool,pattern FROM grant_row")) {
            while (rs.next()) out.add(new String[]{rs.getString(1), rs.getString(2)});
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return out;
    }

    @Override
    public synchronized void saveTodos(String sessionId, String todosJson) {
        try (PreparedStatement ps = db.prepareStatement(
                "INSERT INTO todo(session_id,data) VALUES(?,?) ON CONFLICT(session_id) DO UPDATE SET data=excluded.data")) {
            ps.setString(1, sessionId);
            ps.setString(2, todosJson);
            ps.executeUpdate();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public String loadTodos(String sessionId) {
        try (PreparedStatement ps = db.prepareStatement("SELECT data FROM todo WHERE session_id=?")) {
            ps.setString(1, sessionId);
            ResultSet rs = ps.executeQuery();
            return rs.next() ? rs.getString(1) : "[]";
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * 把 WAL 边文件回放进主库（{@code TRUNCATE} 模式），让 {@code harness.db} 在任何时刻都自洽可拷。
     *
     * <p>为什么用 TRUNCATE 而不是 PASSIVE：PASSIVE 允许"别的连接还在读 WAL"时一帧都不搬，
     * 返回值无法区分"搬完了"和"根本没人让我搬"；TRUNCATE 会在回放后把 -wal 截到 0 字节，
     * 这才是"主库已经吃进全部数据"的<b>可验证</b>证据。单连接 + 写者串行（本类所有写方法都
     * {@code synchronized}）下不存在并发读者，TRUNCATE 不会卡在锁上。
     *
     * <h2>为什么日志里报的是字节数，而不是 PRAGMA 的帧数</h2>
     * TRUNCATE 成功后 SQLite 返回的 {@code (busy, log, checkpointed)} 是 {@code (0, 0, 0)}
     * —— 帧计数在截零时被一并清掉（实测：搬了 4MB 仍然回 {@code log=0 moved=0}）。
     * 若按帧数判"有没有东西可搬"，每次真做了回放的 checkpoint 都会被降级成 debug，
     * 于是"停服时到底回放了多少"这条最该留下的证据永远看不见。
     * 所以改成<b>前后各测一次 -wal 的字节数</b>：差值就是本次回放进主库的量，
     * 与 PRAGMA 的返回口径无关，也更好对外解释。
     *
     * <p>刻意<b>不</b>做 {@code VACUUM}：它会重建整库，几百 MB 的历史会话足以吃光
     * {@code FlushDefaults.DEF_EXIT_BUDGET_MS}，而它省下的磁盘与"数据是否落库"无关。
     *
     * @return 一句话描述（{@code moved=Nbytes busy=…}）；{@code busy=1} 说明没搬干净（会打 WARN）
     */
    @Override
    public synchronized String checkpoint(long deadlineMs) {
        if (closed) return "already-closed";
        long before = walBytes();
        try (java.sql.Statement st = db.createStatement()) {
            // 连接已关（close 之后又被人调一次）时 createStatement 会抛，交给下面的 catch；
            // 不用 db.isClosed() 判空是为了少一个 checked 异常分支。
            try (ResultSet rs = st.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)")) {
                if (!rs.next()) return "no-op";
                int busy = rs.getInt(1);
                long after = walBytes();
                // moved 允许为负或 0：0 = 本来就没待回放的数据（一次性命令的常态）。
                long moved = Math.max(0, before - after);
                boolean overBudget = deadlineMs != dev.harnessj.common.FlushDefaults.NO_DEADLINE
                        && deadlineMs - System.currentTimeMillis() <= 0;
                String r = "busy=" + busy + " walBefore=" + before + " walAfter=" + after
                        + " moved=" + moved + "bytes" + (overBudget ? " 已超预算" : "");
                // busy=1 是真问题（WAL 还留着，进程被硬杀就看不到最新数据），必须出声。
                // 无数据可搬时降 debug：sessions/revert 这类一次性命令每次都关库，
                // 无脑 INFO 会把"真正的回放"淹在噪音里（CR-1.3 每类节点有界条数）。
                if (busy == 1) log.warn("wal_checkpoint 未完成 {}", r);
                else if (moved > 0) log.info("wal_checkpoint {}", r);
                else log.debug("wal_checkpoint {}", r);
                return r;
            }
        } catch (Exception e) {
            throw new IllegalStateException("wal_checkpoint failed: " + e.getMessage(), e);
        }
    }

    /**
     * 当前 {@code <db>-wal} 的字节数；取不到返回 -1（不影响 checkpoint 本身）。
     *
     * <p>走文件系统而不是 {@code PRAGMA page_count}：目的就是给"回放发生了多少"一个
     * 外部也能复核的数字——运维 {@code ls -la} 看到的与日志里写的必须是同一个口径。
     */
    private long walBytes() {
        try {
            return dbFile != null && Files.isRegularFile(walFile()) ? Files.size(walFile()) : -1L;
        } catch (Exception unreadable) {
            return -1L;
        }
    }

    private java.nio.file.Path walFile() {
        return dbFile.resolveSibling(dbFile.getFileName() + "-wal");
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        // 先 checkpoint 再置位：顺序反过来下面那次 checkpoint 会被自己的 closed 短路成
        // "already-closed"，等于关库永远不回放进主库（WAL 边文件留在原地等下一次开库才搬）。
        try {
            // 关连接前自己先回一次放：close() 有多条调用路径（onClose 编排、直接关库的测试、
            // eval/bench 的收尾），只靠 FlushCoordinator 注册那一步会漏掉它们。
            // 预算给满（此刻已在收尾路径上），失败只留痕不拦关闭 —— 关闭本身必须成功，
            // 否则 SQLite 文件描述符会一直挂着。
            checkpoint(dev.harnessj.common.FlushDefaults.NO_DEADLINE);
        } catch (Exception bad) {
            log.warn("关闭前 wal_checkpoint 失败（不影响关库）: {}", bad.getMessage());
        }
        closed = true;
        try {
            db.close();
        } catch (Exception ignore) {
        }
    }
}
