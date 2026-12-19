package dev.harnessj.common.prompts;

/**
 * 错误救援指南（Recovery 按错误码注入给模型的祈使句）。
 */
public final class RecoveryPrompts {

    /** 引擎注入统一命名空间标记。
     *
     * <p><b>为什么刻意不含"系统/system"字样</b>：旧标签把"系统"二字与中文用途名放进方括号，
     * 形状正撞模型对 system prompt 的先验——实测被误记并幻化成另一句"要求输出摘要"的伪指令写进正文，
     * 下一轮模型自己重新读到即自我坐实，再经用户引用扩散到其它会话（治理文档 §一）。
     * 命名空间前缀既可 grep，也不会与模型既有先验混淆。
     *
     * <p>本注释刻意<b>不复写</b>旧字面量：javadoc 被 read_file 读入后会成为 observation 里的同类
     * 字符串，等于让治理文档自己当回声源（评审文档 N4 实证踩过）。
     */
    public static final String NS = "[harness-j ";

    /** 注入标签统一形态：{@code [harness-j <用途>]}。所有引擎文案都以此起头，便于 grep 与前端按前缀识别。 */
    public static String label(String purpose) {
        return NS + purpose + "] ";
    }

    /** 救援指南标签（随 hint 一起存，使文案在任何渲染路径都自带署名）。 */
    public static final String LABEL = label("排障提示");

    public static final String EDIT_NOT_FOUND = "请先用 read_file 重读最新内容与缩进，再重试 edit_file。";
    public static final String EDIT_MULTI_MATCH = "在 old_text 中增加上下相邻行以保证唯一，或设置 replace_all。";
    public static final String STALE_CONTENT =
            "错误里已附目标区间最新片段：据此重写 old_text 后直接再 edit_file 即可，"
                    + "不要整文件重读（白烧 token）；锚点行找不到时才 read_file 该区域。";
    /**
     * 同文件并发写、等锁超时。关键是把「继续重试」和「换路」分开指：
     * 对面还活着就等一轮再来，文件早就没动说明是残留/跨进程占用，重试只会一直撞。
     */
    public static final String EDIT_BUSY =
            "同一文件被并发写占用。先判断：文件最后变化若在 10 秒内 → 对面还在写，"
                    + "先做别的不依赖该文件的改动，隔 30-60 秒再重试本次编辑；"
                    + "若已几十秒没变化 → 多半是其它 harness 进程或外部工具在写，"
                    + "别再重试（会反复撞同一把锁），改用 bash 明确改该文件，或提示用户错开这两个会话。"
                    + "根治办法是给并发会话指定不同工作目录/worktree。";
    public static final String FILE_NOT_FOUND = "勿凭空猜路径，先用 glob（如 pattern=\"**/文件名片段*\"）或 read_file 列目录确认结构。";
    public static final String NO_SUCH_FILE = "先用 glob 按名字找，或 read_file 传目录看一层，别用 bash find 扫盘。";
    public static final String PERMISSION_DENIED = "检查工作区权限限制，或换一个可写位置。";
    public static final String BASH_EXIT = "阅读上方 stderr 输出修正命令参数后重试，勿原样重复同一命令。";
    public static final String NET_UNREACHABLE =
            "该域名在本机不可达（DNS/防火墙），不要再换 URL 重试同一站点。"
                    + "优先改用 web_fetch 工具（会如实回报状态码），或直接用你已有的知识作答并声明未经联网核实。";
    public static final String WEB_HTTP = "URL 存在但返回了错误状态码，不要重试同一 URL；检查路径/参数或换权威来源。";
    public static final String WEB_SCHEME_DENIED = "web_fetch 只支持 http/https；读本地文件请用 read_file。";
    /**
     * 注：曾有 {@code SHELL_MASKED}（"退出码被后续命令覆盖"）与 Recovery 里的
     * {@code ERR_SHELL_MASKED} 分支，但工具层从不发这个码 —— 该场景实际由
     * {@code BashTool} 以 {@code ERR_CMD_NOT_FOUND}/{@code ERR_NET_UNREACHABLE} +
     * {@code ToolPrompts.BASH_ERR_*_DESC}（其中已含"别用 cmd1; echo exit=$? 包装"）覆盖，
     * 且 pipefail 由 {@code ToolDefaults.DEF_BASH_PIPEFAIL_PREFIX} 强制注入。
     * 死匹配与孤儿常量已由 RecoveryHintGuardTest.codesStillEmittedByToolLayer 拦下并清除。
     */
    public static final String CMD_NOT_FOUND =
            "该命令在本机不存在（注意 GNU/BSD 差异与 macOS 缺少部分 GNU 工具），"
                    + "换成 POSIX/系统自带等价物，或用 web_fetch/read_file 达到同一目的；不要重试同一命令。";
    public static final String TIMEOUT = "常驻服务请转后台：nohup <cmd> > /tmp/x.log 2>&1 &";
    public static final String SYNTAX_ERROR = "检查引号与转义，确保命令可直接在终端运行。";

    private RecoveryPrompts() {
    }
}
