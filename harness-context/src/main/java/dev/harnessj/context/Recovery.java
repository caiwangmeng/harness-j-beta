package dev.harnessj.context;

import dev.harnessj.common.prompts.RecoveryPrompts;

/**
 * Error Recovery 注入：按工具名 + 领域错误码匹配，向 ToolResult 追加祈使句"救援指南"，
 * 把报错变成排障 SOP 扳机。[JC F-14][详细设计 §4.4]
 *
 * <p>工具层已内嵌稳定错误码（ERR_*），此处按码匹配，避免脆弱的中英文案 contains。
 */
public final class Recovery {

    private Recovery() {
    }

    /**
     * 返回增强后的输出（无匹配则原样返回，不污染）。
     */
    public static String enhance(String toolName, String rawError) {
        if (rawError == null || !rawError.startsWith("ERROR:") && !containsCode(rawError)) {
            return rawError;
        }
        String hint = hintFor(toolName, rawError);
        return hint == null ? rawError : rawError + RecoveryPrompts.PREFIX + hint;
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
        // shell 语义类
        if (err.contains("ERR_SHELL_MASKED"))
            return RecoveryPrompts.SHELL_MASKED;
        if (err.contains("ERR_CMD_NOT_FOUND") || err.contains("command not found"))
            return RecoveryPrompts.CMD_NOT_FOUND;
        if (err.contains("超时") || err.contains("DeadlineExceeded"))
            return RecoveryPrompts.TIMEOUT;
        if (err.contains("syntax error")) return RecoveryPrompts.SYNTAX_ERROR;
        return null;
    }
}
