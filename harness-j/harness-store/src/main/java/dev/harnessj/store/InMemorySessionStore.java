package dev.harnessj.store;

import dev.harnessj.common.StoreDefaults;
import dev.harnessj.schema.Ids;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.Part;
import dev.harnessj.schema.Seq;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * 内存版会话存储：让引擎可即时冒烟跑通。SQLite(WAL) 事件溯源版是正式实现，
 * 接口一致，替换装配即可（详细设计 §8.1）。并发用 per-session RWMutex + 深拷贝视图。[JC F-11]
 */
public final class InMemorySessionStore implements SessionStore {

    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final Map<String, List<Message>> history = new ConcurrentHashMap<>();
    private final Map<String, List<Task>> tasks = new ConcurrentHashMap<>();
    private final Map<String, List<String>> events = new ConcurrentHashMap<>();
    private final Map<String, ReentrantReadWriteLock> locks = new ConcurrentHashMap<>();
    private final List<String[]> grants = new CopyOnWriteArrayList<>();
    private final Map<String, String> todos = new ConcurrentHashMap<>();
    private final Map<String, double[]> ratioStates = new ConcurrentHashMap<>();
    /**
     * 侧栏自定义顺序（id → 序号，小者在上）。与 SQLite 版的 {@code session.ord} 同语义：
     * 两个实现的 listSessions 必须给出同一顺序，否则换后端就会看到列表乱跳。
     */
    private final Map<String, Integer> orders = new ConcurrentHashMap<>();

    private static String taskIdOf(Task t) {
        return switch (t) {
            case Task.Compaction c -> c.taskId();
            case Task.Subtask s -> s.taskId();
        };
    }

    private ReentrantReadWriteLock lock(String id) {
        return locks.computeIfAbsent(id, k -> new ReentrantReadWriteLock());
    }

    @Override
    public Session create(String id, String workDir, String model) {
        Session s = Session.create(id, workDir, model);
        sessions.put(id, s);
        history.put(id, new ArrayList<>());
        tasks.put(id, new ArrayList<>());
        // 新会话置顶：取当前最小序 -1，与 SQLite 版 create 里的 MIN(ord)-1 同口径
        // （两侧必须一致，否则换后端就能看到列表位置突变）。
        int head = orders.values().stream().mapToInt(Integer::intValue).min().orElse(1) - 1;
        orders.put(id, head);
        return s;
    }

    @Override
    public Optional<Session> session(String id) {
        return Optional.ofNullable(sessions.get(id));
    }

    @Override
    public List<Session> listSessions() {
        // 与 SQLite 版同口径：自定义序（小者在上）优先，未落序的排最后并按创建时间倒序。
        List<Session> out = new ArrayList<>(sessions.values());
        out.sort(Comparator
                .comparingInt((Session s) -> orders.getOrDefault(s.id(), Integer.MAX_VALUE))
                .thenComparing(s -> s.createdAt() == null ? java.time.Instant.MAX : s.createdAt(),
                        Comparator.reverseOrder())
                .thenComparing(Session::id, Comparator.nullsLast(Comparator.naturalOrder())));
        return out;
    }

    @Override
    public void saveOrders(List<String> orderedIds) {
        if (orderedIds == null || orderedIds.isEmpty()) return;
        int i = 1;
        for (String sid : orderedIds) {
            if (sid == null || sid.isBlank()) continue;
            orders.put(sid, i++);
        }
    }

    @Override
    public void updateSession(Session session) {
        sessions.put(session.id(), session);
    }

    @Override
    public boolean deleteSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return false;
        boolean removed = sessions.remove(sessionId) != null;
        history.remove(sessionId);
        tasks.remove(sessionId);
        events.remove(sessionId);
        todos.remove(sessionId);
        ratioStates.remove(sessionId);
        locks.remove(sessionId);
        // 顺序位也要一起清：留着的话该 id 若被复用（同名重建），会继承上一个会话的位置
        orders.remove(sessionId);
        return removed;
    }

    @Override
    public Message appendMessage(String sessionId, Message msg) {
        Message stored = (msg.id() == null || msg.id().isBlank())
                ? new Message(Ids.next(), msg.role(), msg.toolCallId(), msg.parts(), msg.usage(),
                msg.finishReason(), msg.summary(), msg.createdAt())
                : msg;
        var lock = lock(sessionId);
        lock.writeLock().lock();
        try {
            history.computeIfAbsent(sessionId, k -> new ArrayList<>()).add(stored);
        } finally {
            lock.writeLock().unlock();
        }
        return stored;
    }

    @Override
    public void replaceMessage(String sessionId, Message msg) {
        var lock = lock(sessionId);
        lock.writeLock().lock();
        try {
            List<Message> list = history.get(sessionId);
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).id().equals(msg.id())) {
                    list.set(i, msg);
                    return;
                }
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    @Override
    public void appendPart(String sessionId, String messageId, Part part) {
        var lock = lock(sessionId);
        lock.writeLock().lock();
        try {
            for (Message m : history.getOrDefault(sessionId, List.of())) {
                if (m.id().equals(messageId)) {
                    List<Part> ps = new ArrayList<>(m.parts());
                    ps.add(part);
                    replaceInternal(sessionId, m.withParts(Collections.unmodifiableList(ps)));
                    return;
                }
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    @Override
    public void updateToolState(String sessionId, String messageId, String callId, Part.ToolState state) {
        var lock = lock(sessionId);
        lock.writeLock().lock();
        try {
            for (Message m : history.getOrDefault(sessionId, List.of())) {
                if (m.id().equals(messageId)) {
                    List<Part> ps = new ArrayList<>();
                    for (Part p : m.parts()) {
                        if (p instanceof Part.ToolCallPart tc && tc.callId().equals(callId)) {
                            ps.add(tc.withState(state));
                        } else {
                            ps.add(p);
                        }
                    }
                    replaceInternal(sessionId, m.withParts(Collections.unmodifiableList(ps)));
                    return;
                }
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    private void replaceInternal(String sessionId, Message msg) {
        List<Message> list = history.get(sessionId);
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).id().equals(msg.id())) {
                list.set(i, msg);
                return;
            }
        }
    }

    @Override
    public List<Message> messages(String sessionId) {
        var lock = lock(sessionId);
        lock.readLock().lock();
        try {
            return List.copyOf(history.getOrDefault(sessionId, List.of()));
        } finally {
            lock.readLock().unlock();
        }
    }

    @Override
    public List<Message> workingMemory(String sessionId) {
        return Projection.workingMemory(messages(sessionId));
    }

    /**
     * 下标即游标：history 按插入序，seq = index + {@link StoreDefaults#DEF_SEQ_START}（与 SQLite 侧对齐）。
     */
    @Override
    public List<Seq> pageMessages(String sessionId, long beforeSeq, int limit) {
        List<Seq> out = new ArrayList<>();
        if (sessionId == null || limit <= 0) return out;
        var lock = lock(sessionId);
        lock.readLock().lock();
        try {
            List<Message> list = history.getOrDefault(sessionId, List.of());
            int to = beforeSeq <= 0 ? list.size() : (int) Math.min(list.size(), Math.max(0, beforeSeq - StoreDefaults.DEF_SEQ_START));
            int from = Math.max(0, to - limit);
            for (int i = from; i < to; i++) {
                out.add(new Seq(i + (long) StoreDefaults.DEF_SEQ_START, list.get(i)));
            }
        } finally {
            lock.readLock().unlock();
        }
        return out;
    }

    @Override
    public long lastSeq(String sessionId) {
        var lock = lock(sessionId);
        lock.readLock().lock();
        try {
            List<Message> list = history.get(sessionId);
            return list == null || list.isEmpty() ? 0 : list.size() - 1L + StoreDefaults.DEF_SEQ_START;
        } finally {
            lock.readLock().unlock();
        }
    }

    @Override
    public int messageCount(String sessionId) {
        var lock = lock(sessionId);
        lock.readLock().lock();
        try {
            return history.getOrDefault(sessionId, List.of()).size();
        } finally {
            lock.readLock().unlock();
        }
    }

    @Override
    public int turnCount(String sessionId) {
        var lock = lock(sessionId);
        lock.readLock().lock();
        try {
            int n = 0;
            // 渲染轨（与 SqliteSessionStore.turnCount 的 SQL 主路径同一判据）：引擎注入不算一轮。
            // 两版 store 必须一致 —— 测试与页面都靠"换 store 不改轮数"这条前提。
            for (Message m : history.getOrDefault(sessionId, List.of())) {
                if (m != null && m.isRenderTurn()) n++;
            }
            return n;
        } finally {
            lock.readLock().unlock();
        }
    }

    @Override
    public void enqueueTask(String sessionId, Task task) {
        tasks.computeIfAbsent(sessionId, k -> Collections.synchronizedList(new ArrayList<>())).add(task);
    }

    @Override
    public List<Task> peekTasks(String sessionId) {
        return List.copyOf(tasks.getOrDefault(sessionId, List.of()));
    }

    @Override
    public void completeTask(String sessionId, String taskId) {
        tasks.getOrDefault(sessionId, List.of()).removeIf(t -> taskId.equals(taskIdOf(t)));
    }

    @Override
    public void appendEvent(String sessionId, String type, String payloadJson) {
        events.computeIfAbsent(sessionId, k -> Collections.synchronizedList(new ArrayList<>()))
                .add(type + "\t" + payloadJson);
    }

    @Override
    public String latestEventPayload(String sessionId, String type) {
        if (sessionId == null || type == null) return null;
        List<String> list = events.get(sessionId);
        if (list == null) return null;
        String prefix = type + "\t";
        synchronized (list) {
            for (int i = list.size() - 1; i >= 0; i--) {
                String row = list.get(i);
                if (row.startsWith(prefix)) return row.substring(prefix.length());
            }
        }
        return null;
    }

    @Override
    public List<String> recentEventPayloads(String sessionId, String type, int limit) {
        if (sessionId == null || type == null || limit <= 0) return List.of();
        List<String> list = events.get(sessionId);
        if (list == null) return List.of();
        int n = Math.min(limit, StoreDefaults.DEF_EVENT_SCAN_MAX);
        String prefix = type + "\t";
        List<String> out = new ArrayList<>(n);
        synchronized (list) {
            // 倒着收够 n 条就停，再翻成升序 —— 与 SqliteSessionStore 的 ORDER BY seq DESC + LIMIT 同语义
            for (int i = list.size() - 1; i >= 0 && out.size() < n; i--) {
                String row = list.get(i);
                if (row.startsWith(prefix)) out.add(row.substring(prefix.length()));
            }
        }
        Collections.reverse(out);
        return out;
    }

    @Override
    public void addUsage(String sessionId, double cost, long in, long cacheRd, long cacheWr, long out) {
        Session s = sessions.get(sessionId);
        if (s != null) sessions.put(sessionId, s.addUsage(cost, in, cacheRd, cacheWr, out));
    }

    @Override
    public void addTurns(String sessionId, long n) {
        Session s = sessions.get(sessionId);
        if (s != null && n > 0) sessions.put(sessionId, s.addTurns(n));
    }

    @Override
    public void setTitle(String sessionId, String title) {
        Session s = sessions.get(sessionId);
        if (s != null) sessions.put(sessionId, s.withTitle(title));
    }

    @Override
    public void setWorkDir(String sessionId, String workDir) {
        Session s = sessions.get(sessionId);
        if (s != null) sessions.put(sessionId, s.withWorkDir(workDir));
    }

    @Override
    public void saveRatioState(String sessionId, double sTokens, double sChars) {
        if (sessionId == null) return;
        ratioStates.put(sessionId, new double[]{sTokens, sChars});
    }

    @Override
    public double[] loadRatioState(String sessionId) {
        double[] v = ratioStates.get(sessionId);
        return v == null || v.length < 2 || v[1] <= 0 ? null : v.clone();
    }

    @Override
    public void saveGrant(String tool, String pattern) {
        grants.add(new String[]{tool, pattern});
    }

    @Override
    public List<String[]> loadGrants() {
        return List.copyOf(grants);
    }

    @Override
    public void saveTodos(String sessionId, String todosJson) {
        todos.put(sessionId, todosJson);
    }

    @Override
    public String loadTodos(String sessionId) {
        return todos.getOrDefault(sessionId, "[]");
    }
}
