package dev.harnessj.tool.builtin;

import dev.harnessj.common.ToolDefaults;
import dev.harnessj.common.prompts.ToolPrompts;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 文件状态跟踪 + 同文件写互斥。[OC file-mutation.ts:144][详细设计 §5.2、§376 per-path 串行]
 *
 * <p>两件事：
 * <ol>
 *   <li><b>CAS 基准</b>：记录「某会话上次 read 时」的内容摘要，供 edit 判陈旧。摘要键含 sessionId——
 *       否则 A 会话编辑后写入的摘要会被 B 会话读到，跨会话互相误判。原实现另有更致命的坑：
 *       recordRead 从没被任何地方调用，wasRead 恒 false，整道闸门是死代码。</li>
 *   <li><b>per-path 写锁</b>：锁的是「读盘→匹配→写回」这一小段（毫秒级），<b>不是整个 run</b>。
 *       多会话并发改同一文件时，后到者短等待而非直接失败——等待只烧墙钟不烧 token，
 *       而报错重试要烧一整轮往返。等满仍拿不到才落 ERR_EDIT_BUSY 交给模型。</li>
 * </ol>
 *
 * <p>局限（有意为之，不假装解决）：锁表在进程内，只覆盖同一 serve 进程下的多会话；
 * CLI 进程与 serve 进程之间、两个 serve 实例之间互不可见，那层只能靠 {@link #writeAtomicUtf8}
 * 保证「文件不会被写烂」，防不了 last-writer-wins。
 */
public final class FileStates {

    /** 摘要/锁条目上限：超了就整表重来（持有期毫秒级，清空安全）。 */
    private static final int MAX_ENTRIES = 4096;

    /**
     * 摘要表：key = sessionId + SEP + 绝对路径。
     * 用 (char)1 当分隔符而不是空格——路径里可能出现空格，"a"+" b" 与 "a b" 会撞键。
     */
    private static final String SEP = String.valueOf((char) 1);
    private static final ConcurrentHashMap<String, String> READ_HASH = new ConcurrentHashMap<>();

    /** per-path 写锁，键为绝对路径。 */
    private static final ConcurrentHashMap<String, ReentrantLock> WRITE_LOCKS = new ConcurrentHashMap<>();

    /**
     * 当前持锁者（path → 持有会话 + 取锁时刻）。纯观测用：等锁超时时要据此告诉模型
     * 「对面是谁、等了多久、文件最近还写没写」，否则模型只能盲重试。
     */
    private static final ConcurrentHashMap<String, Holder> LOCK_OWNERS = new ConcurrentHashMap<>();

    /** 持锁者。会话 id 为空表示持有者是别的 harness 进程或外部工具（进程内锁看不见它们）。 */
    public record Holder(String sessionId, long sinceMs) {
        /** 已持有时长（毫秒）。 */
        public long heldMs() {
            return Math.max(0, System.currentTimeMillis() - sinceMs);
        }
    }

    private FileStates() {
    }

    // ==================== CAS 基准 ====================

    /** 摘要算法：SHA-256 前 8 字节 hex。原来的 hashCode()+length 两行对调就能同码，太弱。 */
    private static String digest(String content) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) sb.append(Character.forDigit((d[i] >> 4) & 0xf, 16))
                    .append(Character.forDigit(d[i] & 0xf, 16));
            return sb.toString();
        } catch (Exception e) {
            // SHA-256 是 JDK 必备算法，理论不走这里；真发生就退化成长度，至少还能挡住长度变化的外部改写
            return "len" + content.length();
        }
    }

    private static String key(String sessionId, Path p) {
        return (sessionId == null ? "-" : sessionId) + SEP + p.toAbsolutePath().normalize();
    }

    /** 防泄漏：会话数 x 文件数会无界增长；CAS 基准丢了最多退化成不做陈旧检查，不影响正确性。 */
    private static void put(String key, String hash) {
        if (READ_HASH.size() > MAX_ENTRIES) READ_HASH.clear();
        READ_HASH.put(key, hash);
    }

    public static void recordRead(String sessionId, Path p, String content) {
        put(key(sessionId, p), digest(content));
    }

    /** 本会话是否读过该文件。没读过 → edit 跳过陈旧判定（宁可漏判也不误伤）。 */
    public static boolean wasRead(String sessionId, Path p) {
        return READ_HASH.containsKey(key(sessionId, p));
    }

    public static boolean unchangedSinceRead(String sessionId, Path p, String currentDiskContent) {
        String prev = READ_HASH.get(key(sessionId, p));
        return prev != null && prev.equals(digest(currentDiskContent));
    }

    public static void markChanged(String sessionId, Path p, String newContent) {
        put(key(sessionId, p), digest(newContent));
    }

    /** 会话删除/结束时清理，免得长跑的 serve 攒下已删会话的条目。 */
    public static void forgetSession(String sessionId) {
        if (sessionId == null) return;
        String prefix = sessionId + SEP;
        READ_HASH.keySet().removeIf(k -> k.startsWith(prefix));
    }

    // ==================== per-path 写锁 ====================

    private static ReentrantLock lockFor(Path p) {
        String k = p.toAbsolutePath().normalize().toString();
        if (WRITE_LOCKS.size() > MAX_ENTRIES) WRITE_LOCKS.clear();
        return WRITE_LOCKS.computeIfAbsent(k, x -> new ReentrantLock());
    }

    /**
     * 持锁执行一次「读改写」。等待分两段：
     * <ol>
     *   <li><b>段1 短等待</b>：最长 {@link #waitBudgetMs()}，每 {@code DEF_EDIT_LOCK_POLL_MS} 醒一次，
     *       顺带检查 ctx 是否已取消——用户在页面点了停止必须能立刻脱身，不能卡在锁上。</li>
     *   <li><b>段2 让位</b>：等满仍拿不到就返回 busy。锁只覆盖毫秒级 I/O，等满这么久说明对面
     *       多半不是本进程的正常写竞争（别的 harness 进程 / 卡死的 run），继续让模型干等没意义。</li>
     * </ol>
     *
     * @param sessionId 仅用于记录持锁者（报错文案要能指出对面是谁），可为 null
     */
    public static <T> LockResult<T> withPathLock(dev.harnessj.ctx.Ctx ctx, String sessionId, Path p,
                                                 IoAction<T> action) throws Exception {
        String k = p.toAbsolutePath().normalize().toString();
        ReentrantLock lk = lockFor(p);
        long deadline = System.currentTimeMillis() + waitBudgetMs();
        boolean got = false;
        int waitedMs = 0;
        while (true) {
            if (ctx != null && ctx.isCancelled()) throw new InterruptedException("run-cancelled");
            if (lk.tryLock(ToolDefaults.DEF_EDIT_LOCK_POLL_MS, TimeUnit.MILLISECONDS)) {
                got = true;
                break;
            }
            waitedMs += ToolDefaults.DEF_EDIT_LOCK_POLL_MS;
            if (System.currentTimeMillis() >= deadline) break;
        }
        if (!got) return new LockResult<>(null, true, waitedMs);
        LOCK_OWNERS.put(k, new Holder(sessionId, System.currentTimeMillis()));
        try {
            return new LockResult<>(action.run(), false, waitedMs);
        } finally {
            LOCK_OWNERS.remove(k);
            lk.unlock();
        }
    }

    /** 该文件当前的持锁者；未被持有（或持有者是其它进程）返回 null。 */
    public static Holder ownerOf(Path p) {
        return LOCK_OWNERS.get(p.toAbsolutePath().normalize().toString());
    }

    /**
     * 等锁超时的错误正文：把「等了多久 / 对面是谁 / 它持有多久 / 文件多久没动」摊开，
     * 模型才有依据决定是重试还是换路（而不是照着通用救援文案盲重试，互相踩）。
     * 放在这里而不是 ToolPrompts：需要读锁表，而 ToolPrompts 所在的 common 层不能反向依赖 tool 层。
     */
    public static String busyText(Path p, int waitedMs) {
        Holder h = ownerOf(p);
        String owner = h == null ? ToolPrompts.EDIT_BUSY_OTHER_OWNER
                : (h.sessionId() == null || h.sessionId().isBlank() ? ToolPrompts.EDIT_BUSY_SELF_UNKNOWN : h.sessionId());
        long heldSec = h == null ? waitedMs / 1000 : h.heldMs() / 1000;
        long ageSec = Math.max(0, (System.currentTimeMillis() - mtimeMs(p)) / 1000);
        return String.format(ToolPrompts.EDIT_BUSY, waitedMs / 1000, owner, heldSec, ageSec);
    }

    /**
     * 等待预算：{@code -Dharness.edit.lock.wait.ms} → 环境变量 {@code HARNESS_EDIT_LOCK_WAIT_MS} → 常量默认。
     * 系统属性这一层主要是给离线自检用的（进程内不能改 env，否则测 ERR_EDIT_BUSY 得真等 60s）。
     */
    private static long waitBudgetMs() {
        String v = System.getProperty("harness.edit.lock.wait.ms");
        if (v == null || v.isBlank()) v = System.getenv("HARNESS_EDIT_LOCK_WAIT_MS");
        if (v != null && !v.isBlank()) {
            try {
                long n = Long.parseLong(v.trim());
                if (n >= 0) return Math.min(n, ToolDefaults.DEF_EDIT_LOCK_WAIT_MAX_MS);
            } catch (NumberFormatException ignore) {
                // 非法值走默认，不让排障变量把写路径打死
            }
        }
        return ToolDefaults.DEF_EDIT_LOCK_WAIT_MS;
    }

    @FunctionalInterface
    public interface IoAction<T> {
        T run() throws Exception;
    }

    /** {@code value} 仅在 {@code busy=false} 时有意义；{@code waitedMs} 供日志观测竞争烈度。 */
    public record LockResult<T>(T value, boolean busy, int waitedMs) {
    }

    // ==================== 原子写 ====================

    /**
     * UTF-8 原子写：同目录临时文件 + ATOMIC_MOVE，自动建父目录。
     *
     * <p>edit_file 原来是裸 {@code Files.writeString}（truncate 后写），并发读方会读到半截内容，
     * 再基于残缺文本编辑就把文件永久写坏了——这比丢一次改动严重得多。
     */
    public static void writeAtomicUtf8(Path target, String content) throws IOException {
        Path parent = target.getParent();
        if (parent != null) Files.createDirectories(parent);
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp." + System.nanoTime());
        try {
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException noAtomic) {
                // 文件系统不支持原子替换：退化为普通 move（读方看到 tmp 或完整旧文件，不会看到半截）
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    public static String readUtf8(Path p) {
        try {
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 行切分（唯一口径）：与 {@code Files.readAllLines} 同语义——\r\n / \n / \r 都是终止符，
     * 末尾终止符不额外产生空行，空内容返回空表。
     *
     * <p>read_file 展示行号、EditTool 定位陈旧区间都必须走它：两边行序一旦不一致，
     * 模型按错误提示里的行号写 old_text 就会持续 EDIT_NOT_FOUND。
     */
    public static List<String> linesOf(String content) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < content.length(); i++) {
            char c = content.charAt(i);
            if (c == '\n' || c == '\r') {
                out.add(cur.toString());
                cur.setLength(0);
                if (c == '\r' && i + 1 < content.length() && content.charAt(i + 1) == '\n') i++;
            } else {
                cur.append(c);
            }
        }
        // 只有「没有以终止符结尾的最后一行」才算额外一行
        if (cur.length() > 0) out.add(cur.toString());
        return out;
    }

    /**
     * 按 code point 边界把超长单行裁到 {@code max} 个字符。
     *
     * <p>直接 {@code substring(0, max)} 会把 emoji / 生僻字的 UTF-16 代理对劈成两半，
     * 留下游离 high surrogate——吐进 JSON 要么变 U+FFFD，要么让严格的 provider 直接报错。
     * read_file 的行视图与 edit_file 的陈旧窗口都必须走它，保持同一口径。
     */
    public static String clipAtCp(String ln, int max) {
        int cut = Math.min(max, ln.length());
        if (cut > 0 && Character.isHighSurrogate(ln.charAt(cut - 1))) cut--;
        return ln.substring(0, cut);
    }

    /** 最后修改时间（毫秒），取不到返回 0。供错误文案判断对面是否仍在活跃写入。 */
    public static long mtimeMs(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (Exception e) {
            return 0L;
        }
    }

    /** 仅供自检：当前摘要表规模。 */
    static Map<String, String> snapshot() {
        return Map.copyOf(READ_HASH);
    }
}
