package dev.harnessj.context;

import dev.harnessj.common.prompts.RecoveryPrompts;

/**
 * Error Recovery 注入：按领域错误码匹配，产出与工具原文<b>分列</b>的排障提示
 * （不再拼进 ToolResult 尾巴），把报错变成排障 SOP 扳机。[JC F-14][详细设计 §4.4]
 *
 * <p>分列的理由见 {@link #split}：拼进工具输出会让"哪段是引擎写的"在落库时丢失，
 * 且外部内容可仿冒同名前缀冒充引擎指令。
 *
 * <p><b>关于匹配口径的实话</b>：下方 {@code hintFor} 仍以稳定错误码（ERR_*）为主，
 * 但保留了 {@code no such file or directory} / {@code permission denied} /
 * {@code syntax error} / {@code 超时} 等<b>stderr 文案兜底</b> —— 因为 BashTool 对这些失败
 * 尚未产出错误码（{@code BashTool} 内部同样在用 {@code contains("command not found")} 分类）。
 * 删掉这些兜底不会让代码变干净，只会让对应提示<b>静默消失</b>。
 * 根治办法是把 stderr 分类前移到工具层统一发码，见 引擎注入治理-实施清单-20261219.md §六。
 */
public final class Recovery {

    private Recovery() {
    }

    /**
     * 救援指南拆分结果：工具原文与引擎文案<b>分离</b>。
     *
     * @param raw  工具原始输出，一字未改
     * @param hint 引擎要追加的祈使句，<b>已自带标签</b>（{@code [harness-j 排障提示] …}）；
     *             {@code null}=无需注入。调用方只拼 {@code "\n\n"} 分隔符，<b>切勿</b>再叠 {@code PREFIX}（会双标）。
     */
    public record Enhanced(String raw, String hint) {
        public boolean injected() {
            return hint != null;
        }
    }

    /**
     * 拆分式注入：不再返回"拼接后的整串"。
     *
     * <p>{@code hint} 自带命名空间标签：{@code origin} 只是给我们做审计/轮次判据的元数据，
     * <b>模型看不到它</b>。模型能看到的只有文本，所以"这句话是谁说的"必须留在文本里，
     * 否则拆分后它收到的是一句没有署名的祈使句，反而更难判断该不该遵从。
     *
     * <p>旧实现 {@code rawError + PREFIX + hint} 把引擎祈使句焊进工具输出，代价有三：
     * <ul>
     *   <li>落库后无法判别哪段是引擎写的（"这段是引擎写的"这一知识在写入那一刻被丢弃）；</li>
     *   <li>外部内容（网页/日志/仓库文件）只要出现同名前缀即可冒充引擎指令；</li>
     *   <li>模型把引擎文案误记成"系统提示"后自我坐实，形成回声（实测见治理文档 §1）。</li>
     * </ul>
     */
    public static Enhanced split(String toolName, String rawError) {
        if (rawError == null) return new Enhanced(null, null);
        if (!rawError.startsWith("ERROR:") && !containsCode(rawError)) return new Enhanced(rawError, null);
        String hint = hintFor(toolName, rawError);
        return hint == null ? new Enhanced(rawError, null)
                : new Enhanced(rawError, RecoveryPrompts.LABEL + hint);
    }

    private static boolean containsCode(String s) {
        return s.contains("ERR_");
    }

    private static String hintFor(String tool, String err) {
        if (err.contains("ERR_EDIT_NOT_FOUND")) return RecoveryPrompts.EDIT_NOT_FOUND;
        if (err.contains("ERR_EDIT_MULTI_MATCH")) return RecoveryPrompts.EDIT_MULTI_MATCH;
        if (err.contains("ERR_STALE_CONTENT")) return RecoveryPrompts.STALE_CONTENT;
        if (err.contains("ERR_EDIT_BUSY")) return RecoveryPrompts.EDIT_BUSY;
        if (err.contains("ERR_FILE_NOT_FOUND")) return RecoveryPrompts.FILE_NOT_FOUND;
        if (err.contains("no such file or directory")) return RecoveryPrompts.NO_SUCH_FILE;
        if (err.contains("permission denied")) return RecoveryPrompts.PERMISSION_DENIED;
        if (err.contains("ERR_BASH_EXIT")) return RecoveryPrompts.BASH_EXIT;
        // 网络类：把"换 URL 反复试探"这条路堵死，改走 web_fetch / 已有知识
        if (err.contains("ERR_NET_EMPTY") || err.contains("ERR_WEB_UNREACHABLE"))
            return RecoveryPrompts.NET_UNREACHABLE;
        if (err.contains("ERR_WEB_HTTP"))
            return RecoveryPrompts.WEB_HTTP;
        if (err.contains("ERR_WEB_SCHEME") || err.contains("ERR_WEB_DENIED"))
            return RecoveryPrompts.WEB_SCHEME_DENIED;
        if (err.contains("ERR_CMD_NOT_FOUND") || err.contains("command not found"))
            return RecoveryPrompts.CMD_NOT_FOUND;
        if (err.contains("超时") || err.contains("DeadlineExceeded"))
            return RecoveryPrompts.TIMEOUT;
        if (err.contains("syntax error")) return RecoveryPrompts.SYNTAX_ERROR;
        return null;
    }
}
