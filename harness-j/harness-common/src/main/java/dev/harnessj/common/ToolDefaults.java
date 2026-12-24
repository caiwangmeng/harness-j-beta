package dev.harnessj.common;

/**
 * 工具层默认值：输出截断大小、各内置工具超时/上限、MCP 协议版本等。
 */
public final class ToolDefaults {

    // ---- 统一截断 (Truncate) ----
    /** 全局统一输出截断行数（head/tail 共用）。 */
    public static final int DEF_TRUNCATE_MAX_LINES = 2000;
    /** 全局统一输出截断字节/字符数。 */
    public static final int DEF_TRUNCATE_MAX_BYTES = 50 * 1024;
    /** 超长输出落盘子目录名。 */
    public static final String DEF_OUTPUT_STORE_DIR = "tool-output";

    // ---- bash ----
    /** bash 命令默认超时（毫秒）。 */
    public static final long DEF_BASH_TIMEOUT_MS = 120_000L;
    /**
     * 整树扫描类命令（find/grep -r/ls -R/tree/du）的收口时长：模型该用 glob/grep，
     * 给它 120s 只会白等；OC 不钳（它靠 tool description 路由 + rg 本身够快）。
     */
    public static final long DEF_BASH_SCAN_TIMEOUT_MS = 20_000L;
    /** bash 输出滚动缓冲尾部保留上限（字节）。 */
    public static final int DEF_BASH_MAX_CAPTURE_BYTES = 1_000_000;
    /** 静默失败判定的最大输出长度（字符）。 */
    public static final int DEF_BASH_SILENT_FAIL_MAX_CHARS = 4000;
    /** bash 输出读线程收尾等待（毫秒）。 */
    public static final long DEF_BASH_READER_JOIN_MS = 2000L;
    /** bash 进程轮询间隔（毫秒）。 */
    public static final long DEF_BASH_POLL_MS = 300L;
    /** 强制注入的 pipefail 前缀。 */
    public static final String DEF_BASH_PIPEFAIL_PREFIX = "set -o pipefail; ";

    // ---- read_file ----
    /** 默认读取行数。 */
    public static final int DEF_READ_DEFAULT_LIMIT = 2000;
    /** 单行字符上限。 */
    public static final int DEF_READ_MAX_LINE_LENGTH = 2000;
    /**
     * 单次读取总量上限。
     *
     * <p>注意单位口径：ReadTool 的预算循环按**字符**累计（{@code String.length()}，即 UTF-16 code unit），
     * 不是 UTF-8 字节。故对全中文文件，实际吐出的 UTF-8 字节可达 ~3×。文案里统一说「K chars」，
     * 不再谎称 KB；真要按字节限，应改成 outLine.getBytes(UTF_8).length 计价。
     */
    public static final int DEF_READ_MAX_BYTES = 50 * 1024;
    /** limit 参数硬上限：模型传 limit=9999999 时不至于先把 StringBuilder 撑爆再被总量闸拦下。 */
    public static final int DEF_READ_MAX_LIMIT = 5000;
    /**
     * 全文载入阈值（字节）：≤ 此值走「整读 + 登记 CAS 基准」，> 此值走流式窗口（内存 O(窗口)）。
     * 取 2MB 是经验折中：绝大多数源码/配置都在此之下，能保住 edit 的防陈旧写闸门；
     * 超出的基本是日志/数据 dump，本就不该整文件编辑。
     */
    public static final long DEF_READ_FULL_LOAD_BYTES = 2L * 1024 * 1024;
    /** 可读文件体积硬上限（字节）：超了直接拒绝并指路 grep/sed，避免流式扫到 10 分钟。 */
    public static final long DEF_READ_MAX_FILE_BYTES = 20L * 1024 * 1024;
    /** 工作区外目录列举上限。 */
    public static final int DEF_READ_OUTSIDE_DIR_LIMIT = 40;
    /** 工作区内目录列举上限。 */
    public static final int DEF_READ_INSIDE_DIR_LIMIT = 500;
    /** 二进制嗅探窗口（字节）。 */
    public static final int DEF_READ_SNIFF_BYTES = 4096;
    /** 非可打印字符比例阈值（判二进制）。 */
    public static final double DEF_BINARY_NONPRINTABLE_RATIO = 0.30;
    /** 近似候选取前缀字符数。 */
    public static final int DEF_SUGGEST_PREFIX_LEN = 3;
    /** 近似候选最多条数。 */
    public static final int DEF_SUGGEST_MAX = 3;

    // ---- edit / write（多会话并发写同一文件）----
    /**
     * 同文件写锁的最长等待（毫秒）。默认 60s：够把「另一个会话正在写这个文件」这类
     * 毫秒级竞争完全吸收在进程内（零 token 成本），又不至于像无限等那样把一个卡死的
     * run 拖成整轮静默暴死。实测 45s 与 60s 差别不大，取与 approvalTimeout 同量级好记。
     */
    public static final long DEF_EDIT_LOCK_WAIT_MS = 60_000L;
    /** 等待预算上限（环境变量调大也不超过它，防排障变量把写路径永久挂死）。 */
    public static final long DEF_EDIT_LOCK_WAIT_MAX_MS = 300_000L;
    /** 单次 tryLock 轮询步长（毫秒）。要短：停止按钮点下去得在这么久了结等待。 */
    public static final long DEF_EDIT_LOCK_POLL_MS = 500L;
    /** 判定「冲突方仍在活跃写入」的 mtime 新鲜窗口（毫秒）：mtime 在此窗口内变过就算活跃。 */
    public static final long DEF_EDIT_BUSY_ACTIVE_WINDOW_MS = 10_000L;
    /** 等锁超过这个时长（毫秒）才在成功回执里留痕：毫秒级竞争不值得花 token。 */
    public static final long DEF_EDIT_WAIT_NOTE_MS = 2_000L;

    // ---- glob / grep（ripgrep 检索）----
    /** glob 结果上限（对齐 OC glob.ts:49）。 */
    public static final int DEF_SEARCH_GLOB_LIMIT = 100;
    /** grep 结果上限（对齐 OC grep.ts:62）。 */
    public static final int DEF_SEARCH_GREP_LIMIT = 100;
    /** 单次检索硬上限（撞线即返回部分结果并标注，绝不等整棵树扫完；远低于 bash 的 120s）。 */
    public static final long DEF_SEARCH_TIMEOUT_MS = 15_000L;
    /** rg stderr 采集上限（字节）。 */
    public static final int DEF_SEARCH_ERR_BYTES = 8 * 1024;
    /** rg --json 单条记录上限（字节），超过丢弃。 */
    public static final int DEF_SEARCH_MAX_RECORD_BYTES = 64 * 1024;
    /** grep 命中行文本上限（字符）。 */
    public static final int DEF_SEARCH_GREP_LINE_MAX = 2_000;
    /**
     * 模型可自选的 limit 上限。开放 limit 而非分页：多取一些是无状态的，
     * 跳过前 N 条才需要顺序契约（rg 并行遍历顺序不稳定）。[OC core/src/tool/grep.ts:65]
     */
    public static final int DEF_SEARCH_LIMIT_MAX = 200;
    /** context 参数上限（命中行上下各保留的行数）。 */
    public static final int DEF_SEARCH_GREP_CONTEXT_MAX = 10;
    /** 开了 context 时的命中上限：输出行数放大 2N+1 倍，必须同步收紧。 */
    public static final int DEF_SEARCH_GREP_CONTEXT_LIMIT = 30;
    /** Java 兜底路径最多扫多少个文件。 */
    public static final int DEF_SEARCH_SCAN_FILES_MAX = 200_000;
    /** Java 兜底路径跳过超大文件（字节）。 */
    public static final long DEF_SEARCH_GREP_FILE_MAX_BYTES = 5L * 1024 * 1024;
    /** rg 正常收尾时等退出码的时间（毫秒）。 */
    public static final long DEF_SEARCH_EXIT_WAIT_MS = 2_000L;
    /** rg 进程 stderr 收尾等待（毫秒）。 */
    public static final long DEF_SEARCH_READER_JOIN_MS = 500L;
    /** rg 环境变量覆盖名。 */
    public static final String DEF_SEARCH_RG_ENV = "HARNESS_RG";
    /**
     * PATH 未命中时的候选路径（~ 会展开成 user.home）。
     * <p>只列「与账号/机器无关」的通用安装位置：Unix 包管理器目录 + 各平台用户级目录，
     * 因此换用户、换机器仍成立；真正的私有路径用 {@code HARNESS_RG} 显式指定。
     */
    public static final String[] DEF_SEARCH_RG_CANDIDATES = {
            "~/.local/bin/rg", "/opt/homebrew/bin/rg", "/usr/local/bin/rg",
            "~/.cargo/bin/rg", "/usr/bin/rg", "~/.cache/opencode/bin/rg",
            // Windows 常见安装位置（非 win 平台探测时被 isRegularFile 自然过滤掉）
            "~/scoop/shims/rg.exe", "~/AppData/Local/Microsoft/WinGet/Links/rg.exe",
            "C:/ProgramData/chocolatey/bin/rg.exe"};
    /** Java 兜底路径剪枝的重目录（rg 侧靠 .gitignore，兜底没有这个能力）。 */
    public static final String[] DEF_SEARCH_SKIP_DIRS = {
            ".git", ".hg", ".svn", "node_modules", "target", "build", "dist", "out",
            ".venv", "venv", "__pycache__", ".gradle", ".idea", ".m2", "vendor"};

    // ---- web_fetch ----
    /** 单次下载上限（字节）。 */
    public static final int DEF_WEB_MAX_DOWNLOAD_BYTES = 8 * 1024 * 1024;
    /** 正文默认字符数。 */
    public static final int DEF_WEB_DEFAULT_MAX_CHARS = 8_000;
    /** 正文字符数上限。 */
    public static final int DEF_WEB_MAX_CHARS_UPPER = 40_000;
    /** 正文字符数下限。 */
    public static final int DEF_WEB_MAX_CHARS_LOWER = 200;
    /** 默认请求超时（毫秒）。 */
    public static final int DEF_WEB_DEFAULT_TIMEOUT_MS = 15_000;
    /** 请求超时上限（毫秒）。 */
    public static final int DEF_WEB_TIMEOUT_UPPER_MS = 60_000;
    /** 请求超时下限（毫秒）。 */
    public static final int DEF_WEB_TIMEOUT_LOWER_MS = 1_000;
    /** HttpClient 连接超时（秒）。 */
    public static final int DEF_WEB_CONNECT_TIMEOUT_SEC = 10;
    /** 读取块大小（字节）。 */
    public static final int DEF_WEB_READ_BUFFER_BYTES = 8192;
    /** charset meta 嗅探窗口（字节）。 */
    public static final int DEF_WEB_CHARSET_SNIFF_BYTES = 4096;
    /** 错误摘要截断长度（字符）。 */
    public static final int DEF_WEB_BRIEF_CHARS = 400;
    /** User-Agent 默认值。 */
    public static final String DEF_WEB_USER_AGENT = "harness-j/0.1 (agent web_fetch)";
    /** Accept 头默认值。 */
    public static final String DEF_WEB_ACCEPT = "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8";
    /** mode 默认值。 */
    public static final String DEF_WEB_DEFAULT_MODE = "text";

    // ---- 网络可达性缓存 ----
    /** 探测结果缓存 TTL（毫秒）。 */
    public static final long DEF_NET_TTL_MS = 120_000L;

    // ---- task / 子智能体 ----
    /** subagent_type 默认值。 */
    public static final String DEF_TASK_TYPE_DEFAULT = "explore";
    /** task 默认权限档。 */
    public static final String DEF_TASK_PROFILE = "explore";

    // ---- question ----
    /** header 建议长度上限（提示语中的软限制）。 */
    public static final int DEF_QUESTION_HEADER_MAX = 30;

    // ---- read_skill ----
    /** 技能扫描目录。 这里和一阶段披露skill元数据保持一致。 */
    public static final String[] DEF_SKILL_DIRS = ContextDefaults.DEF_SYSTEM_SKILL_DIRS;
    /** 技能扫描目录深度。 */
    public static final int DEF_SKILL_WALK_DEPTH = 2;
    /** frontmatter 定界符。 */
    public static final String DEF_FRONTMATTER_DELIM = "---";

    // ---- mcp ----
    /** MCP 协议版本。 */
    public static final String DEF_MCP_PROTOCOL_VERSION = "2024-11-05";
    /** MCP client 名。 */
    public static final String DEF_MCP_CLIENT_NAME = "harness-j";
    /** MCP client 版本。 */
    public static final String DEF_MCP_CLIENT_VERSION = "0.1";
    /** 关闭进程宽限（秒）。 */
    public static final long DEF_MCP_CLOSE_GRACE_SEC = 3L;
    /** 配置文件路径（相对工作区）。 */
    public static final String DEF_MCP_CONFIG_PATH = ".harness/mcp.json";

    private ToolDefaults() {
    }
}
