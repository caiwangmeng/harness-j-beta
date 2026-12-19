package dev.harnessj.cli.im;

import dev.harnessj.im.ImDefaults;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * chat_id → session_id 的落盘映射（IM 层私有状态）。
 *
 * <p><b>为什么是 properties 而不是 SQLite 表</b>：会话/消息/事件才是引擎的领域概念，
 * 「哪个飞书群对应哪条会话」只有 IM 通道关心。塞进 {@code SessionStore} 就等于让核心存储
 * 为一个可摘除的通道长字段——违背"不启用不影响其他功能"。用 {@code .harness/} 下一个文件，
 * 摘掉飞书时它只是留在磁盘上的一行无用数据，没有任何代码再去读它。
 *
 * <p><b>为什么必须落盘</b>：映射若只活在内存里，serve 每次重启就换一条新会话，
 * 历史与「查看某个任务」全部失效（表现为"昨天那个任务不见了"）。
 *
 * <p>写法是「整文件原子替换」（先写 .tmp 再 {@code ATOMIC_MOVE}）：条目就几行，
 * 追加式写入反而要处理崩溃残留的半行。并发靠 {@link ConcurrentHashMap} + synchronized 存盘，
 * IM 的写入频率是"人发消息"级别，不值得更复杂的机制。
 */
public final class ImBindings {

    private static final dev.harnessj.log.Log log = dev.harnessj.log.Logs.get(ImBindings.class);

    /** 落盘键前缀：open_id → chatId。 */
    private static final String KEY_OPEN_PREFIX = "open.";
    /** 落盘键前缀：sessionId → 用户命名。 */
    private static final String KEY_NAME_PREFIX = "name.";
    /** 一个 chat 最多记几条历史会话（再多没意义：列表卡片也只列 session_list_limit 条）。 */
    private static final int HISTORY_CAP = 30;

    /** chatId → sessionId。 */
    private final Map<String, String> map = new ConcurrentHashMap<>();
    /** chatId → 上次活跃时间（ISO 文本，仅排障用，不参与逻辑）。 */
    private final Map<String, String> touched = new ConcurrentHashMap<>();
    /**
     * chatId → 该 chat 用过的 session_id（最近一条在末尾）。
     *
     * <p>飞书单聊的 chat_id 恒定一条，"一个入口开多条会话"只能由我们维护这一对多关系
     * （豆包文档里那条坑：不能拿 chat_id 当 session key）。
     */
    private final Map<String, List<String>> history = new ConcurrentHashMap<>();
    /** open_id → chatId：机器人菜单事件体里<b>只有 open_id 没有 chat_id</b>，靠它反查该发给谁。 */
    private final Map<String, String> openToChat = new ConcurrentHashMap<>();
    /** sessionId → 用户自定义名（/rename 与网页管理台改名共用，优先于引擎的自动标题）。 */
    private final Map<String, String> names = new ConcurrentHashMap<>();
    private final Path file;

    private ImBindings(Path file) {
        this.file = file;
    }

    /** 从磁盘装载；文件不存在/读坏都退回空表（首次使用是正常状态）。 */
    public static ImBindings load(Path dataDir) {
        Path f = dataDir == null ? null : dataDir.resolve(ImDefaults.BINDING_FILE);
        ImBindings b = new ImBindings(f);
        if (f == null || !Files.isRegularFile(f)) return b;
        try {
            Properties p = new Properties();
            try (var in = Files.newInputStream(f)) {
                p.load(new java.io.InputStreamReader(in, StandardCharsets.UTF_8));
            }
            for (String k : p.stringPropertyNames()) {
                String v = p.getProperty(k);
                if (v == null || v.isBlank()) continue;
                if (k.startsWith(KEY_OPEN_PREFIX)) {
                    b.openToChat.put(k.substring(KEY_OPEN_PREFIX.length()), v);
                } else if (k.startsWith(KEY_NAME_PREFIX)) {
                    b.names.put(k.substring(KEY_NAME_PREFIX.length()), v);
                } else if (k.endsWith(".at")) {
                    b.touched.put(k.substring(0, k.length() - 3), v);
                } else if (k.endsWith(".hist")) {
                    b.history.put(k.substring(0, k.length() - 5), splitIds(v));
                } else {
                    b.map.put(k, v);
                }
            }
            log.info("IM 会话映射已装载 {} 条（open_id {} 条，命名 {} 条，{}）",
                    b.map.size(), b.openToChat.size(), b.names.size(), f);
        } catch (Exception bad) {
            // 读坏了不能当"没有"处理就丢光历史：这里如实报警并保留内存空表，
            // 让用户能在飞书里 /sessions 看到并重新指定，而不是静默新建一堆会话。
            log.warn("IM 会话映射读取失败，本次按空表运行: {} ({})", f, bad.getMessage());
        }
        return b;
    }

    /** 已有映射返回它；没有则用 maker 造一个新会话 id 并记住。 */
    public String resolve(String chatId, java.util.function.Supplier<String> maker) {
        if (chatId == null || chatId.isBlank()) return null;
        String sid = map.get(chatId);
        if (sid != null) {
            touch(chatId);
            return sid;
        }
        String created = maker.get();
        if (created == null || created.isBlank()) return null;
        map.put(chatId, created);
        touch(chatId);
        remember(chatId, created);
        save();
        log.info("IM 新会话绑定 chat={} → session={}", briefId(chatId), created);
        return created;
    }

    /** 人工切换当前会话（{@code /switch}、卡片按钮、菜单新建）：改绑定、记入历史并落盘。 */
    public void rebind(String chatId, String sessionId) {
        if (chatId == null || chatId.isBlank() || sessionId == null || sessionId.isBlank()) return;
        map.put(chatId, sessionId);
        touch(chatId);
        remember(chatId, sessionId);
        save();
    }

    /**
     * 只把 session 记进该 chat 的历史（不切当前）。
     *
     * <p>Web 端改过当前会话后，IM 侧的历史列表不该出现空洞 —— 否则"最近用过"里没有它，
     * 但 /api/sessions 里却有，两边对不上，表现为"我明明建过，列表里找不到"。
     *
     * <p>{@code ConcurrentHashMap.compute} 里改 CopyOnWriteArrayList：容量裁剪是"读-改-写"，
     * 不加锁时两条菜单事件并发能把彼此的条目覆盖掉（历史少一条不会崩，但会话列表缺条目
     * 正是这条链路最怕的失效）。
     */
    public void remember(String chatId, String sessionId) {
        if (chatId == null || chatId.isBlank() || sessionId == null || sessionId.isBlank()) return;
        history.compute(chatId, (k, cur) -> {
            List<String> next = new ArrayList<>(cur == null ? 1 : cur.size() + 1);
            if (cur != null) for (String s : cur) if (!s.equals(sessionId)) next.add(s);
            next.add(sessionId);                 // 末尾=最近
            while (next.size() > HISTORY_CAP) next.remove(0);
            // compute 的返回值必须是线程安全实现：读侧（渲染列表卡片）可能同时遍历它。
            return new CopyOnWriteArrayList<>(next);
        });
    }

    /** 该 chat 用过的会话（最近在前）。 */
    public List<String> history(String chatId) {
        List<String> l = chatId == null ? null : history.get(chatId);
        if (l == null || l.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(l);
        java.util.Collections.reverse(out);
        return List.copyOf(out);
    }

    /** 记下"这个 open_id 最近在哪个 chat 里说话"（菜单事件据此定位发送目标）。 */
    public void bindOpenId(String openId, String chatId) {
        if (openId == null || openId.isBlank() || chatId == null || chatId.isBlank()) return;
        if (chatId.equals(openToChat.get(openId))) {
            openToChat.put(openId, chatId);
            return;   // 没变化就不写盘：入站每条消息都会走到这里，别把磁盘写疯
        }
        openToChat.put(openId, chatId);
        save();
    }

    /** open_id → 最近活跃 chatId（菜单事件没有 chat_id，只能反查）。 */
    public String chatOfOpenId(String openId) {
        return openId == null || openId.isBlank() ? null : openToChat.get(openId);
    }

    /**
     * 反向：某个 chat 是由哪些 open_id 学到的（网页管理台把 chat 缩略显示时要能说出"这是谁"）。
     *
     * <p>之所以是一对多：同一条单聊理论上会被多个 operator 事件学到（换设备/换账号点开同一
     * 会话），只留最后一条会让排障时看不出"映射被谁改写过"。
     */
    public List<String> opensOf(String chatId) {
        if (chatId == null || chatId.isBlank()) return List.of();
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, String> e : openToChat.entrySet()) {
            if (chatId.equals(e.getValue())) out.add(e.getKey());
        }
        return List.copyOf(out);
    }

    /** 最近活跃时刻（ISO 文本，仅网页管理台展示用；没记过返回空串）。 */
    public String touchedAt(String chatId) {
        String v = chatId == null ? null : touched.get(chatId);
        return v == null ? "" : v;
    }

    /**
     * 把菜单期间用 open_id 暂建的绑定，迁到真正的单聊 chat_id 上。
     *
     * <p><b>为什么必须迁</b>：菜单事件里没有 chat_id，第一次点「新建会话」时我们只能把会话
     * 挂在 open_id 下。若不做迁移，用户接着在单聊里发第一条消息时走的是
     * {@code sessionOf(chat_id)} —— 查不到就新建一条，于是刚点的"新建会话"被静默丢掉，
     * 表现为"点了新建，发出去的话还是接在老对话后面"。这正是豆包文档里那条
     * 「open_id → 当前 session 映射必须自己维护」的实际落点。
     *
     * <p>只迁一次（迁完 open_id 那条键就删掉），且<b>不覆盖</b> chat_id 上已有的绑定：
     * 那条 chat 早已绑着会话说明它在正常用，拿 open_id 的暂存去顶只会把人现在的会话换掉。
     *
     * @return 迁过去的 session id；没有可迁的返回 null
     */
    public synchronized String adopt(String openId, String chatId) {
        if (openId == null || openId.isBlank() || chatId == null || chatId.isBlank()) return null;
        if (openId.equals(chatId)) return null;
        String pending = map.get(openId);
        openToChat.put(openId, chatId);          // 无论有没有暂存，都记下"这个人在这条 chat 里"
        if (pending == null || map.containsKey(chatId)) return null;
        map.remove(openId);
        map.put(chatId, pending);
        touch(chatId);
        List<String> hist = history.remove(openId);
        if (hist != null) for (String s : hist) remember(chatId, s);
        remember(chatId, pending);
        save();
        log.info("IM 菜单暂存会话已归入单聊 open={} chat={} → session={}", briefId(openId), briefId(chatId), pending);
        return pending;
    }

    /**
     * 菜单事件的投递目标：优先用人家正在用的那条单聊 chat_id；
     * 从没发过消息时（没有映射）退回 open_id —— 飞书出站支持以 open_id 直发单聊。
     *
     * <p>注意 open_id 只是<b>兜底</b>键：{@link #adopt} 会在第一条真实消息到来时把它换掉。
     */
    public String menuTarget(String openId) {
        String chat = chatOfOpenId(openId);
        if (chat != null) return chat;
        return map.containsKey(openId) ? openId : chat;
    }

    /** 会话的用户命名（{@code /rename}、网页管理台）；没有返回 null，渲染时退回引擎自动标题。 */
    public String nameOf(String sessionId) {
        return sessionId == null ? null : names.get(sessionId);
    }

    public void setName(String sessionId, String name) {
        if (sessionId == null || sessionId.isBlank()) return;
        if (name == null || name.isBlank()) names.remove(sessionId);
        else names.put(sessionId, name.trim());
        save();
    }

    public Map<String, String> nameSnapshot() {
        return Map.copyOf(names);
    }

    /**
     * 会话被删掉时清掉所有指向它的记录（网页管理台删除后必须调，否则 IM 绑定会指向一条
     * 已不存在的会话，表现为「发消息出去毫无反应」—— {@link #peek} 只看映射不看库）。
     *
     * @return 有多少条 chat 的当前绑定因此被摘掉
     */
    public synchronized int forget(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return 0;
        int n = 0;
        java.util.Iterator<Map.Entry<String, String>> it = map.entrySet().iterator();
        while (it.hasNext()) {
            if (sessionId.equals(it.next().getValue())) {
                it.remove();
                n++;
            }
        }
        for (Map.Entry<String, List<String>> e : history.entrySet()) e.getValue().remove(sessionId);
        names.remove(sessionId);
        if (n > 0 || !map.containsKey(sessionId)) save();
        return n;
    }

    /** 只查不建（{@code /status} 用）。 */
    public String peek(String chatId) {
        return chatId == null ? null : map.get(chatId);
    }

    /** 反向找：某个 session 被哪个 chat 绑定（会话列表卡片要标「当前」）。 */
    public String chatOf(String sessionId) {
        if (sessionId == null) return null;
        for (Map.Entry<String, String> e : map.entrySet()) {
            if (sessionId.equals(e.getValue())) return e.getKey();
        }
        return null;
    }

    public Map<String, String> snapshot() {
        return Map.copyOf(map);
    }

    /** open_id→chat 快照（网页管理台显示"这条 chat 属于谁"）。 */
    public Map<String, String> openSnapshot() {
        return Map.copyOf(openToChat);
    }

    public int size() {
        return map.size();
    }

    private void touch(String chatId) {
        touched.put(chatId, Instant.now().toString());
    }

    /** 落盘失败只 warn：映射丢了最坏是"下次重连建新会话"，不该打断引擎。 */
    private synchronized void save() {
        if (file == null) return;
        try {
            Properties p = new Properties();
            for (Map.Entry<String, String> e : map.entrySet()) p.setProperty(e.getKey(), e.getValue());
            for (Map.Entry<String, String> e : touched.entrySet()) p.setProperty(e.getKey() + ".at", e.getValue());
            for (Map.Entry<String, List<String>> e : history.entrySet()) {
                p.setProperty(e.getKey() + ".hist", String.join(" ", e.getValue()));
            }
            for (Map.Entry<String, String> e : openToChat.entrySet()) p.setProperty(KEY_OPEN_PREFIX + e.getKey(), e.getValue());
            for (Map.Entry<String, String> e : names.entrySet()) p.setProperty(KEY_NAME_PREFIX + e.getKey(), e.getValue());
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            try (var out = Files.newOutputStream(tmp)) {
                p.store(new java.io.OutputStreamWriter(out, StandardCharsets.UTF_8),
                        "harness-j IM 会话映射：chat→session、chat 的会话历史(.hist)、open_id→chat(open.)、会话命名(name.)"
                                + "（IM 通道私有；删除本文件不影响其他功能）");
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException bad) {
            log.warn("IM 会话映射写盘失败（内存仍生效）: {}", bad.getMessage());
        } catch (UnsupportedOperationException bad) {
            // 极少数文件系统不支持 ATOMIC_MOVE：退回普通覆盖，别因此丢掉这次更新。
            log.warn("IM 映射目标文件系统不支持原子移动，改用直接覆盖: {}", bad.getMessage());
            try {
                Properties p = new Properties();
                for (Map.Entry<String, String> e : map.entrySet()) p.setProperty(e.getKey(), e.getValue());
                try (var out = Files.newOutputStream(file)) {
                    p.store(new java.io.OutputStreamWriter(out, StandardCharsets.UTF_8), "harness-j IM bindings");
                }
            } catch (IOException worse) {
                log.warn("IM 映射覆盖写也失败: {}", worse.getMessage());
            }
        }
    }

    /** {@code .hist} 的值是空格分隔的 session id 序列（id 本身不含空格，见 sessionIdFor 的清洗）。 */
    private static List<String> splitIds(String v) {
        List<String> out = new ArrayList<>();
        for (String s : v.trim().split("\\s+")) if (!s.isBlank()) out.add(s);
        return new CopyOnWriteArrayList<>(out);
    }

    /** 日志用短 id（open_id/chat_id 都是 20+ 字符，全量打印刷屏）。 */
    public static String briefId(String s) {
        if (s == null || s.isEmpty()) return "-";
        return s.length() <= 12 ? s : s.substring(0, 8) + "…" + s.substring(s.length() - 4);
    }

    /** 会话 id：{@code fs-} + chatId 尾段。稳定可复算（同一群永远同一 id），且被 Web 列表认作用户会话。 */
    public static String sessionIdFor(String chatId) {
        String tail = chatId == null ? "" : chatId.replaceAll("[^0-9a-zA-Z]", "");
        if (tail.length() > 12) tail = tail.substring(tail.length() - 12);
        return ImDefaults.SESSION_PREFIX + (tail.isEmpty() ? String.format("%06x", System.currentTimeMillis() & 0xffffff) : tail);
    }
}
