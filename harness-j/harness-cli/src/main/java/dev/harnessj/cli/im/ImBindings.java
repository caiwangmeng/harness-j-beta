package dev.harnessj.cli.im;

import dev.harnessj.im.ImDefaults;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;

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

    /** chatId → sessionId。 */
    private final Map<String, String> map = new ConcurrentHashMap<>();
    /** chatId → 上次活跃时间（ISO 文本，仅排障用，不参与逻辑）。 */
    private final Map<String, String> touched = new ConcurrentHashMap<>();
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
                if (k.endsWith(".at")) b.touched.put(k.substring(0, k.length() - 3), v);
                else b.map.put(k, v);
            }
            log.info("IM 会话映射已装载 {} 条（{}）", b.map.size(), f);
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
        save();
        log.info("IM 新会话绑定 chat={} → session={}", brief(chatId), created);
        return created;
    }

    /** 人工切换当前会话（{@code /switch}）：改绑定并落盘。 */
    public void rebind(String chatId, String sessionId) {
        if (chatId == null || chatId.isBlank() || sessionId == null || sessionId.isBlank()) return;
        map.put(chatId, sessionId);
        touch(chatId);
        save();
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
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            try (var out = Files.newOutputStream(tmp)) {
                p.store(new java.io.OutputStreamWriter(out, StandardCharsets.UTF_8),
                        "harness-j IM chat→session 映射（IM 通道私有；删除本文件不影响其他功能）");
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

    /** 日志用短 id（open_id/chat_id 都是 20+ 字符，全量打印刷屏）。 */
    private static String brief(String s) {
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
