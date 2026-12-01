package dev.harnessj.context;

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
        return hint == null ? rawError : rawError + "\n\n[系统救援指南]: " + hint;
    }

    private static boolean containsCode(String s) {
        return s.contains("ERR_");
    }

    private static String hintFor(String tool, String err) {
        if (err.contains("ERR_EDIT_NOT_FOUND")) return "请先用 read_file 重读最新内容与缩进，再重试 edit_file。";
        if (err.contains("ERR_EDIT_MULTI_MATCH")) return "在 old_text 中增加上下相邻行以保证唯一，或设置 replace_all。";
        if (err.contains("ERR_STALE_CONTENT")) return "文件已被外部改动，先 read_file 再 edit_file，勿基于旧内容编辑。";
        if (err.contains("ERR_FILE_NOT_FOUND")) return "勿凭空猜路径，先用 bash `ls -la` 或 `find` 确认目录结构。";
        if (err.contains("no such file or directory")) return "先用 bash ls / find 确认路径存在。";
        if (err.contains("permission denied")) return "检查工作区权限限制，或换一个可写位置。";
        if (err.contains("ERR_BASH_EXIT")) return "阅读上方 stderr 输出修正命令参数后重试，勿原样重复同一命令。";
        // 网络类：把"换 URL 反复试探"这条路堵死，改走 web_fetch / 已有知识
        if (err.contains("ERR_NET_EMPTY") || err.contains("ERR_WEB_UNREACHABLE"))
            return "该域名在本机不可达（DNS/防火墙），不要再换 URL 重试同一站点。"
                    + "优先改用 web_fetch 工具（会如实回报状态码），或直接用你已有的知识作答并声明未经联网核实。";
        if (err.contains("ERR_WEB_HTTP"))
            return "URL 存在但返回了错误状态码，不要重试同一 URL；检查路径/参数或换权威来源。";
        if (err.contains("ERR_WEB_SCHEME") || err.contains("ERR_WEB_DENIED"))
            return "web_fetch 只支持 http/https；读本地文件请用 read_file。";
        // shell 语义类
        if (err.contains("ERR_SHELL_MASKED"))
            return "退出码被后续命令覆盖了：用 `set -o pipefail` + `&&` 串联，或干脆不要自己 echo $?，"
                    + "让 harness 直接拿真实退出码。";
        if (err.contains("ERR_CMD_NOT_FOUND") || err.contains("command not found"))
            return "该命令在本机不存在（注意 GNU/BSD 差异与 macOS 缺少部分 GNU 工具），"
                    + "换成 POSIX/系统自带等价物，或用 web_fetch/read_file 达到同一目的；不要重试同一命令。";
        if (err.contains("超时") || err.contains("DeadlineExceeded"))
            return "常驻服务请转后台：nohup <cmd> > /tmp/x.log 2>&1 &";
        if (err.contains("syntax error")) return "检查引号与转义，确保命令可直接在终端运行。";
        return null;
    }
}
