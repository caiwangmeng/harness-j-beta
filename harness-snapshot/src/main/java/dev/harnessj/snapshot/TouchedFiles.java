package dev.harnessj.snapshot;

import dev.harnessj.common.ToolNames;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.Part;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 从会话消息里还原「本会话写过的文件」，作为 revert 的作用域白名单。
 *
 * <p>为什么从消息还原而不是内存记账：{@code harness-j revert} 是<b>另起一个 JVM 进程</b>
 * （实测 Main.revert 走 Assemble.build），进程内任何记录都是空的。消息历史是唯一
 * 跨进程可信的事实来源。
 *
 * <p>为什么必须要白名单：影子仓 {@code add -A} 扫整个工作区，revert 时若照单全收，
 * 别的会话刚创建的文件会被判成"快照后新增"直接 {@code delete}（实测缺陷）。
 *
 * <p>只认写类工具的 path：edit_file / write_file。bash 改的文件无法可靠识别
 * （命令里可能是任意路径、重定向、rm），所以<b>刻意不纳入</b>——宁可 revert 少动一个
 * bash 产物（保守、可见、可再手动处理），也不要在用户没预期的情况下删文件。
 */
public final class TouchedFiles {

    private TouchedFiles() {
    }

    /**
     * @param messages 该会话的全量消息（含 assistant 的 ToolCallPart）
     * @param workDir  该会话的工作目录，用于把相对 path 解析成绝对路径
     * @return 绝对规范化路径集合；无写操作时为空集（调用方应据此判断"无可撤销内容"）
     */
    public static Set<Path> of(List<Message> messages, Path workDir) {
        Set<Path> out = new LinkedHashSet<>();
        if (messages == null || workDir == null) return out;
        for (Message m : messages) {
            for (Part p : m.parts()) {
                if (!(p instanceof Part.ToolCallPart tc)) continue;
                if (!isWriteTool(tc.name())) continue;
                String raw = pathArg(tc.arguments());
                if (raw == null || raw.isBlank()) continue;
                Path abs;
                try {
                    Path q = Path.of(raw);
                    abs = (q.isAbsolute() ? q : workDir.resolve(raw)).toAbsolutePath().normalize();
                } catch (Exception bad) {
                    continue;   // 非法路径串直接跳过，别让它影响其余文件的还原
                }
                if (abs.startsWith(workDir.toAbsolutePath().normalize())) out.add(abs);
            }
        }
        return out;
    }

    /** 只有这两个工具会改文件内容；read/glob/grep 等只读不参与。 */
    private static boolean isWriteTool(String name) {
        return ToolNames.EDIT_FILE.equals(name) || ToolNames.WRITE_FILE.equals(name);
    }

    /**
     * 该会话的检查点序列（每轮 StepFinish 记的「轮前快照」hash，按轮次升序）。
     *
     * <p>CLI 的 {@code harness revert} 与 serve 的 {@code /api/revert} 都要用它，
     * 原先两边各写一份遍历逻辑——重复必然漂移（比如一边漏了 null 过滤），收在此处。
     *
     * <p>注意语义：{@code list.get(i)} 是第 i 轮<b>开始前</b>的状态，所以"撤销最近 N 轮"
     * 取下标 {@code size-N}，而不是第 N 个元素。无工具调用的轮次也会产生检查点，
     * 因此只改了 1 个文件的会话可能要 N=2 才回到写入前——这是轮次数，不是文件版本数。
     */
    public static List<String> checkpoints(List<Message> messages) {
        List<String> out = new ArrayList<>();
        if (messages == null) return out;
        for (Message m : messages) {
            for (Part p : m.parts()) {
                if (p instanceof Part.StepFinish sf && sf.snapshotHash() != null && !sf.snapshotHash().isBlank()) {
                    out.add(sf.snapshotHash());
                }
            }
        }
        return out;
    }

    /**
     * 从工具入参 JSON 里抠出 path 值。
     *
     * <p>手写字面量扫描而不引 jackson：harness-snapshot 不必为此新增依赖，
     * 而 path 永远是扁平字符串字段，够用。取不到就返回 null（当作未写该文件，保守）。
     */
    private static String pathArg(String json) {
        if (json == null || json.isBlank()) return null;
        int k = json.indexOf("\"path\"");
        if (k < 0) return null;
        int colon = json.indexOf(':', k + 6);
        if (colon < 0) return null;
        int i = colon + 1;
        while (i < json.length() && Character.isWhitespace(json.charAt(i))) i++;
        if (i >= json.length() || json.charAt(i) != '"') return null;
        StringBuilder sb = new StringBuilder();
        for (i++; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '\\' && i + 1 < json.length()) {
                char n = json.charAt(++i);
                sb.append(switch (n) {
                    case 'n' -> '\n';
                    case 't' -> '\t';
                    case 'r' -> '\r';
                    case '"' -> '"';
                    case '\\' -> '\\';
                    case '/' -> '/';
                    default -> n;
                });
                continue;
            }
            if (c == '"') return sb.toString();
            sb.append(c);
        }
        return null;   // JSON 被截断（模型输出超限）→ 不猜
    }
}
