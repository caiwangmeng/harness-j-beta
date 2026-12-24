package dev.harnessj.common.prompts;

import dev.harnessj.common.ToolDefaults;

/**
 * 工具层发给模型的提示词：description、schema 与运行时指引/错误模板。
 * schema/description 里引用的默认值（120s 超时、2000 行等）在本类内用 ToolDefaults 格式化，
 * 保证"提示词说的数"和"代码真用的数"永远同源。[OC shell/prompt.ts:96 把 ${defaultTimeoutMs} 直接渲染进文案]
 */
public final class ToolPrompts {

    // ==================== bash ====================
    /** 整树扫描命令的收口秒数（用于拼进 description）。 */
    public static final int BASH_SCAN_TIMEOUT_SEC = (int) (ToolDefaults.DEF_BASH_SCAN_TIMEOUT_MS / 1000);
    /**
     * 路由表放在 bash 的 description 里而不是 system：模型决定敲命令的那一刻才会读到它。[OC shell/prompt.ts:96-107]
     */
    public static final String BASH_DESCRIPTION =
            "在绑定工作区目录下执行 shell 命令并返回合并的 stdout/stderr。命令失败会把错误原样返回以便你排障。"
                    + " 输出过长会保留尾部（错误多在结尾）并落盘给路径。"
                    + " 不要用 bash 做这些事，改用对应工具："
                    + " 找文件用 glob（不是 find/ls -R）、搜内容用 grep（不是 grep -r）"
                    + "、读文件用 read_file（不是 cat/head/tail）、改文件用 edit_file（不是 sed/awk）、"
                    + "看网页用 web_fetch（不是 curl）。"
                    + " 整树扫描命令 (find/fd/grep -r/ls -R) 的默认超时会被收口到 "
                    + BASH_SCAN_TIMEOUT_SEC + "s；确实要全盘扫就显式传 timeout。";
    public static final String BASH_SCHEMA = """
            {"type":"object","properties":{
              "command":{"type":"string","description":"要在 bash 中执行的命令，支持 && 链式与管道。常驻服务请用 nohup ... & 转后台。"},
              "timeout":{"type":"integer","description":"可选超时秒数，默认 %d；find/grep -r 之类整树扫描默认收口在 %ds"}},
             "required":["command"]}""".formatted(ToolDefaults.DEF_BASH_TIMEOUT_MS / 1000, BASH_SCAN_TIMEOUT_SEC);
    /** 扫描类命令被提前收口时的说明（拼在超时文案尾部）。 */
    public static final String BASH_SCAN_CLAMPED =
            "\n\n[已收口] 这是整树扫描命令，默认只给 %ds（不是 %ds），因为你要的几乎一定是找文件/搜内容——"
                    + "那是 glob/grep 工具的活（走 ripgrep，够数即止，与目录体量无关）。"
                    + "请改用 glob/grep；确实要全盘扫再显式传 timeout。";
    public static final String BASH_MISSING_COMMAND = "缺少 command 参数";
    /** 静默失败中文释义。 */
    public static final String BASH_ERR_CMD_NOT_FOUND_DESC = "命令不存在（本机没有该可执行文件）";
    public static final String BASH_ERR_DNS_DESC = "DNS 解析失败，域名不可达";
    public static final String BASH_ERR_REFUSED_DESC = "连接被拒";
    public static final String BASH_ERR_CONN_TIMEOUT_DESC = "连接超时";
    public static final String BASH_ERR_TLS_DESC = "TLS 握手失败";
    public static final String BASH_ABORTED = "命令因任务取消被终止 (ERR_ABORTED)";
    /** 超时提示：%s = 已捕获尾部输出，%d = 超时秒数。 */
    public static final String BASH_TIMEOUT_TMPL = "命令超时(>%ds)，已终止。已捕获输出(尾部)：\n%s"
            + "\n\n[提示] 常驻服务请转后台：nohup <cmd> > /tmp/x.log 2>&1 &；"
            + "若这是 find/grep 之类整树扫描，请改用 glob / grep 工具（内部走 ripgrep，够数即止，不会超时）。";
    public static final String BASH_NET_EMPTY_OUTPUT_HINT =
            "（无输出）网络请求失败：多为 DNS 不通 / 连接被重置 / 超时。curl -s 会把错误吞掉，"
                    + "请改用 web_fetch（走 JVM 系统代理，实测可达），或显式加 -x \"$https_proxy\" 与 -w '%{http_code}'。";
    /** 执行报错：前缀。 */
    public static final String BASH_EXIT_PREFIX = "执行报错 (ERR_BASH_EXIT): exit=";
    public static final String BASH_NET_ZERO_EXIT_HINT =
            "命令退出码为 0 但没有任何输出，且这是网络请求 (ERR_NET_EMPTY)："
                    + "\n  curl -sL 会静默吞掉失败（DNS 不通、被重置、超时都可能返回 0）。"
                    + "\n  请改用 web_fetch，或加 `-w '%{http_code}'` 显式取状态码再判断。";
    public static final String BASH_OK_NO_OUTPUT = "命令执行成功，无终端输出";
    /** 隐藏失败提示：%s = 释义，%s = 错误码，尾部为原始输出。 */
    public static final String BASH_HIDDEN_FAILURE_TMPL =
            "命令退出码为 0，但输出里有明确失败信号：%s (%s)。若你写了 `cmd1; echo exit=$?`，shell 只会把最后一条命令的"
                    + "状态当整体退出码，harness 因此看不到失败——请去掉这类包装。\n%s";

    // ==================== glob / grep ====================
    public static final String GLOB_DESCRIPTION =
            "按 glob 模式快速列文件名（内部走 ripgrep，自动跳过 .git/.gitignore/node_modules/target 等重目录）。"
                    + " 不确定文件在哪先用它，别用 bash 的 find/grep 扫全盘——大目录会一路撞满 shell 超时。"
                    + " 默认返回 100 条，limit 可调到 200；撞上限会提示你收窄模式或调大 limit。"
                    + " 默认不含隐藏文件；要找 .github/.gitlab 这类目录，直接把 path 指到该目录。";
    public static final String GLOB_SCHEMA = """
            {"type":"object","properties":{
              "pattern":{"type":"string","description":"glob 模式，如 \\"**/*.java\\"、\\"src/**/*.ts\\"、\\"*.{yml,yaml}\\"。不含 / 时按文件名匹配任意层级"},
              "path":{"type":"string","description":"搜索目录（相对工作区或绝对路径）。留空即用当前工作目录，不要填 \\"undefined\\" 或 \\"null\\""},
              "limit":{"type":"integer","description":"最多返回几个文件，默认 %d，上限 %d。结果被截断时优先收窄 pattern/path，其次才调大 limit"}},
             "required":["pattern"]}""".formatted(ToolDefaults.DEF_SEARCH_GLOB_LIMIT, ToolDefaults.DEF_SEARCH_LIMIT_MAX);
    /**
     * grep 的 description 要教"选哪个 mode"和"格式怎么读"：参数进了 schema 不等于会被用，
     * 回执文案不提新参数时模型在截断那一轮永远学不会它。[OC shell/prompt.ts:100-107 同思路]
     */
    public static final String GREP_DESCRIPTION =
            "按正则搜文件内容（内部走 ripgrep，同样自动跳过 .git/node_modules/target 等重目录）。"
            + " mode 四选一，选错就是白跑一轮：content=带行号的命中内容(默认，配 context 可同时拿邻接上下文，"
            + "省掉随后的 read_file)；files=只要文件名列表(判断某改动波及哪些文件)；count=每文件命中几次降序"
            + "(排热点、确认有没有漏改)；no_match_files=反向找不含该模式的文件(审计『哪些类没打日志』)。"
            + " content 输出格式同 rg：先一行『文件:』，其后『  Line 90: 命中行』、『  L 89- 邻接上下文』，"
            + "两组命中不连续时用『  --』分隔。"
            + " path 可给目录也可直接指单个文件；include 按文件类型收窄（如 \"*.java\"、\"*.{ts,tsx}\"），"
            + " 用它比在 pattern 里挑后缀干净。"
            + " 大小写：pattern 全小写时忽略大小写，含大写则严格匹配，所以别写 [Tt]runcate 这种正则。"
            + " limit 控制返回条数（content=命中条数，files/count/no_match_files=文件数），默认 100、上限 200；"
            + " 开了 context 时上限自动收紧到 30。"
            + " 会搜隐藏文件，但 .env 等密钥文件的内容一律屏蔽（要看用 read_file 走审批）。"
            + " 别用 bash 的 grep -r / rg 递归扫盘，那会撞满 shell 超时。";
    public static final String GREP_SCHEMA = """
            {"type":"object","properties":{
              "pattern":{"type":"string","description":"正则（ripgrep 语法），字面量里的点号等需自行转义，如 \\"log\\\\.info\\"、\\"class\\\\s+\\\\w+\\""},
              "path":{"type":"string","description":"搜索目录或单个文件（相对工作区或绝对路径），默认当前工作目录"},
              "include":{"type":"string","description":"文件过滤 glob，如 \\"*.java\\" 或 \\"*.{ts,tsx}\\""},
              "mode":{"type":"string","enum":["content","files","count","no_match_files"],"description":"content=带行号的命中内容(默认)；files=只列文件名；count=每文件命中数降序；no_match_files=列出不含该模式的文件"},
              "context":{"type":"integer","description":"仅 mode=content 生效：命中行上下各保留几行上下文，默认 0，上限 %d。给 2-3 可直接据此 edit_file，但命中上限会收紧到 %d 条"},
              "limit":{"type":"integer","description":"返回条数上限：content 按命中条数、files/count/no_match_files 按文件数。默认 %d，上限 %d；context>0 时无论给多少都收紧到 %d"}},
             "required":["pattern"]}""".formatted(ToolDefaults.DEF_SEARCH_GREP_CONTEXT_MAX,
            ToolDefaults.DEF_SEARCH_GREP_CONTEXT_LIMIT, ToolDefaults.DEF_SEARCH_GREP_LIMIT,
            ToolDefaults.DEF_SEARCH_LIMIT_MAX, ToolDefaults.DEF_SEARCH_GREP_CONTEXT_LIMIT);
    public static final String SEARCH_MISSING_PATTERN = "缺少 pattern 参数";
    /** 非法 mode：%s = 模型给的值。 */
    public static final String SEARCH_BAD_MODE =
            "mode 取值非法: '%s' (ERR_BAD_MODE)。合法值: content(命中内容) / files(文件名) / count(每文件命中数) / no_match_files(不含该模式的文件)。";
    /** no_match_files 形态下"空结果"的真实含义。 */
    public static final String SEARCH_ALL_MATCH = "扫到的文件全都含该模式，没有可列的反例";
    /** 命中被密钥屏蔽策略吃掉时的说明。 */
    public static final String SEARCH_SECRET_FILTERED =
            "命中落在 .env 等密钥文件里，已按安全策略屏蔽（grep 不返回密钥内容）。确需查看请用 read_file，它会走审批。";
    public static final String SEARCH_NO_MATCH =
            "没有匹配结果（pattern 全小写时已忽略大小写，所以这是真没有，别再换大小写重试）";
    public static final String SEARCH_BAD_PATH = "路径不存在: %s";
    public static final String SEARCH_GLOB_PATH_NOT_DIR = "glob 的 path 必须是目录，不能是文件: %s";
    public static final String SEARCH_TRUNCATED_TMPL =
            "\n\n(结果已截断：只返回前 %d 条。可以：收窄 pattern/path/include；"
                    + "改 mode=count 看总量分布、mode=files 只要文件名；调大 limit（上限 %d）；"
                    + "范围更大的探索用 task 子智能体。)";
    /** 带上下文时的截断说明：%d = 已收紧后的命中上限。 */
    public static final String SEARCH_TRUNCATED_CTX_TMPL =
            "\n\n(结果已截断：带 context 时命中上限收紧到 %d 条以免吃光输出预算。"
                    + "想要更多：把 context 调小或设 0（此时 limit 可到 %d）、改 mode=files/count，或收窄 pattern/path。)";
    public static final String SEARCH_TIMEOUT_NOTE =
            "\n\n(目录过大，%ds 内没扫完，以上是已扫到的部分。请缩小 path 范围，别整盘扫。)";
    public static final String SEARCH_PARTIAL_NOTE = "\n\n(部分文件不可读已跳过，结果可能不完整。)";
    public static final String SEARCH_CANCELLED = "搜索被取消 (ERR_ABORTED)";
    public static final String GREP_FOUND_PREFIX = "共 ";
    public static final String GREP_MATCHES_WORD = " 处命中";
    public static final String GREP_LINE_PREFIX = "  Line ";
    /** 上下文行前缀（与命中行的 "  Line N:" 区分开）。 */
    public static final String GREP_CONTEXT_MARK = "  L ";
    /** 上下文行的连接符：`  L 89- text` 表示 89 行是邻接上下文。 */
    public static final String GREP_CONTEXT_DASH = "- ";
    /** 不连续的上下文分组分隔（同 rg）。 */
    public static final String GREP_GROUP_GAP = "\n  --";
    public static final String GREP_FILE_SUFFIX = ":";

    // ==================== read_file ====================
    public static final String READ_DESCRIPTION =
            "读取文本文件或列目录（带行号 N: 前缀）。path 传目录时只列一层，目录用 / 结尾标记；"
                    + "offset 是起始行(1-indexed)，limit 是读取行数(默认 2000)。"
                    + " 输出被截断时用 offset 续读，勿整文件重读。勿凭空猜路径——先用 glob 找。";
    public static final String READ_SCHEMA = """
            {"type":"object","properties":{
              "path":{"type":"string","description":"相对工作区或绝对路径"},
              "offset":{"type":"integer","description":"起始行，1-indexed，默认 1"},
              "limit":{"type":"integer","description":"读取行数，默认 2000"}},
             "required":["path"]}""";
    public static final String READ_MISSING_PATH = "缺少 path 参数";
    public static final String READ_FILE_NOT_FOUND_PREFIX = "文件不存在 (ERR_FILE_NOT_FOUND): ";
    public static final String READ_BINARY = "二进制文件，无法作为文本读取: ";
    /**
     * 非 UTF-8 文本。%s = 文件名，%s = 绝对路径。
     * 旧行为是抛 MalformedInputException 被兜底成「工具执行异常: Input length = 1」，模型无从自救。
     */
    public static final String READ_NOT_UTF8 =
            "非 UTF-8 编码，无法作为文本读取 (ERR_ENCODING_NOT_UTF8): %s\n"
                    + "该文件含非法 UTF-8 字节序列（可能是 GBK/Big5/latin-1 等）。请勿反复重试 read_file，"
                    + "改用 bash 转码后再读，例如：\n"
                    + "  `iconv -f GBK -t UTF-8 \"%s\" > /tmp/conv.txt`（编码名可换 BIG5/LATIN1/GB18030）\n"
                    + "或先 `file -I` 探测编码。若只是想定位关键字，也可直接用 bash `grep -a` 原样搜索。";
    /** offset 越过文件末尾。%d = 请求的 offset，%d = 实际总行数。旧行为是裸返回空串。 */
    public static final String READ_OFFSET_PAST_EOF =
            "(offset=%d 超出文件范围：该文件共 %d 行。要看的区间请取 offset≤该值。)";
    /**
     * 大文件走流式窗口的附注（该路径不登记 CAS 基准，edit 会跳过陈旧判定，须让模型知情）。
     * %d = 总行数，%d = 全文载入阈值（MB）。
     */
    public static final String READ_LARGE_FILE_NOTE =
            "\n[注] 该文件较大（共 %d 行，超过 %dMB 全文载入阈值），本次按流式窗口读取，"
                    + "未登记编辑防陈旧基准；若要 edit_file 此文件，请先用 grep 定位到具体区间再小窗口读取。";
    /** 体积硬闸。%s = 文件名，%d = 已扫 MB，%d = 上限 MB，%s = 路径。 */
    public static final String READ_TOO_LARGE =
            "文件过大，已拒绝整读 (ERR_FILE_TOO_LARGE): %s（已扫 %dMB，上限 %dMB）\n"
                    + "不要用 read_file 硬啃，改用：\n"
                    + "  bash `sed -n '120,160p' \"%s\"` 取指定行区间，或 `grep -n 关键字 \"%s\"` 先定位再按 offset 精读。";
    /** 单行截断后缀模板：已保留 %d = 保留字符数，%d = 原始字符数（让模型知道被砍多少、该不该换 grep 定位）。 */
    public static final String READ_LINE_TRUNCATED_SUFFIX = "... (truncated: %d of %d chars)";
    /** 总量截断提示头部：%d = 上限（K chars，计量按字符非字节）。 */
    public static final String READ_OUTPUT_CAPPED = "\n(Output capped at %dK chars. Showing lines ";
    public static final String READ_SHOWING_LINES = "\n(Showing lines ";
    public static final String READ_USE_OFFSET_CONTINUE = ". Use offset=";
    public static final String READ_TO_CONTINUE = " to continue.)";
    /** 目录列举截断说明：%d = 总项数，%d = 已列项数，%s = 工作区外标注。 */
    public static final String READ_DIR_CAP_TMPL =
            "\n\n(共 %d 项，仅列前 %d 项%s。要按名字找文件请用 glob 工具、按内容找用 grep 工具，别用 bash `find` 整树扫（大目录会撞满 shell 超时），也别整目录读。)";
    public static final String READ_DIR_OUTSIDE_MARK = "：该目录在工作区外";
    public static final String READ_SUGGEST_HINT = "\n[提示] 你是想找: ";
    public static final String READ_SUGGEST_SUFFIX = " ?";
    public static final String READ_DIR_SUFFIX = "/ (directory)";

    // ==================== write_file ====================
    public static final String WRITE_DESCRIPTION = "创建或整体覆盖写入文件。局部改动请用 edit_file。"
            + "同文件被并发写入时引擎会自动等待取锁；但 write 是整体覆盖，会顶掉其它会话的改动，"
            + "已存在的文件优先用 edit_file 做局部替换。";
    public static final String WRITE_SCHEMA = """
            {"type":"object","properties":{
              "path":{"type":"string"},
              "content":{"type":"string","description":"完整文件内容"}},
             "required":["path","content"]}""";
    public static final String WRITE_MISSING_PATH = "缺少 path 参数";
    /** 写入成功回执：%s = 路径，%d = 字符数。 */
    public static final String WRITE_OK_TMPL = "已写入 %s (%d 字符)";

    // ==================== edit_file ====================
    public static final String EDIT_DESCRIPTION =
            "精准字符串替换编辑。old_text 必须在文件中唯一（除非 replace_all）；失败先 read_file 确认内容与缩进。"
                    + "同文件被并发写入时引擎会自动等待并在最新内容上重放，一般无需重试；"
                    + "报 ERR_STALE_CONTENT/ERR_EDIT_BUSY 时按错误里的最新片段改写，勿整文件重读。";
    public static final String EDIT_SCHEMA = """
            {"type":"object","properties":{
              "path":{"type":"string"},
              "old_text":{"type":"string","description":"要被替换的原文，需足够上下文以保证在文件中唯一"},
              "new_text":{"type":"string","description":"替换后的新内容"},
              "replace_all":{"type":"boolean","description":"true 则替换所有匹配"}},
             "required":["path","old_text","new_text"]}""";
    public static final String EDIT_MISSING_PATH = "缺少 path 参数";
    public static final String EDIT_MISSING_OLD = "缺少 old_text 参数";
    public static final String EDIT_FILE_NOT_FOUND = "文件不存在: %s，请先确认路径或改用 write_file";
    /**
     * 陈旧写。%d = 文件最后改动距今秒数，%d = 文件当前总行数。
     * 带最新片段（见 EDIT_STALE_NEAR_*），模型通常无需再 read_file 全量重读即可重编。
     */
    public static final String EDIT_STALE =
            "目标区间已被其它会话/外部改动覆盖 (ERR_STALE_CONTENT)。文件最后改动在 %d 秒前，现共 %d 行。";
    /** 锚点行没找到时的补充：此时才需要真重读。 */
    public static final String EDIT_STALE_NO_ANCHOR =
            "未能在最新内容中定位 old_text 的锚点行，请 read_file 重读该区域后再编辑。";
    public static final String EDIT_STALE_NEAR_HEAD = "\nold_text 附近最新内容：\n";
    public static final String EDIT_STALE_NEAR_TAIL =
            "\n请直接据此重写 old_text/new_text 后再次 edit_file，不必整文件重读。";
    /** 陈旧但目标区间没被碰到 → 已在最新内容上自动重放成功，只留一句痕。 */
    public static final String EDIT_REPLAYED_NOTE = "（注：期间文件有其它改动，已在最新内容上重放本次替换）";
    /** 等锁成功后留痕：%f = 等待秒数。仅超过提示阈值才追加。 */
    public static final String EDIT_WAITED_NOTE = "，等待并发写 %1$.1fs";
    /**
     * 同文件被别的写者占住、等满预算仍拿不到锁。%d = 已等待秒数，%s = 对面会话，
     * %d = 对面持锁秒数，%d = 文件多久没再变化。文案必须给出「别再盲目重试」的判据，
     * 否则模型会连着撞同一把锁，白烧几轮往返。
     */
    public static final String EDIT_BUSY =
            "该文件正被并发写入，等待 %d 秒仍未拿到写锁 (ERR_EDIT_BUSY)。"
                    + "占用者=%s（已持有 %d 秒），文件最后变化在 %d 秒前。";
    public static final String EDIT_BUSY_OTHER_OWNER = "未知（可能是另一个 harness 进程或外部工具）";
    public static final String EDIT_BUSY_SELF_UNKNOWN = "本进程内的另一个写者";
    /** 等锁期间 run 被用户停止。 */
    public static final String EDIT_CANCELLED = "已取消：等待文件写锁期间该会话被停止 (ERR_CANCELLED)，本次编辑未执行。";
    public static final String WRITE_CANCELLED = "已取消：等待文件写锁期间该会话被停止 (ERR_CANCELLED)，本次写入未执行。";
    public static final String EDIT_NOT_FOUND = "未找到 old_text (ERR_EDIT_NOT_FOUND)。请先用 read_file 重读最新内容与缩进后再编辑。";
    public static final String EDIT_MULTI_MATCH =
            "模糊匹配到 %d 处 (ERR_EDIT_MULTI_MATCH)。请在 old_text 增加上下相邻行以保证唯一，或用 replace_all。";
    /** 编辑成功回执：%s = 达成档位（L1..L4）。 */
    public static final String EDIT_OK_TMPL = "编辑成功 (%s)";

    // ==================== task ====================
    public static final String TASK_DESCRIPTION =
            "派生一个拥有独立上下文的子智能体处理探索类任务，返回浓缩报告。"
                    + " 适合大范围代码搜索/日志分析——避免主上下文膨胀。子智能体只读。";
    public static final String TASK_SCHEMA = """
            {"type":"object","properties":{
              "description":{"type":"string","description":"3-5 词概述"},
              "prompt":{"type":"string","description":"给子智能体的完整任务描述（它看不到当前上下文）"},
              "subagent_type":{"type":"string","description":"explore(只读探路) 或 general"}},
             "required":["description","prompt"]}""";
    public static final String TASK_NO_RUNNER = "task 未绑定 runner";
    public static final String TASK_MISSING_PROMPT = "缺少 prompt";
    public static final String TASK_DENIED_PREFIX = "task(";
    public static final String TASK_DENIED_SUFFIX = ") 被权限策略拒绝";
    /** 子任务报告 XML 包裹：%s = 报告。 */
    public static final String TASK_REPORT_WRAP = "<task state=\"completed\"><task_result>\n%s\n</task_result></task>";

    // ==================== todo ====================
    public static final String TODO_DESCRIPTION =
            "创建/更新当前会话的结构化待办清单（全量替换）。content/status(pending|in_progress|completed)/priority。";
    public static final String TODO_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"todos\":{\"type\":\"array\",\"items\":{\"type\":\"object\","
                    + "\"properties\":{\"content\":{\"type\":\"string\"},\"status\":{\"type\":\"string\"},"
                    + "\"priority\":{\"type\":\"string\"}},\"required\":[\"content\"]}}},\"required\":[\"todos\"]}";
    public static final String TODO_NO_SINK = "todo 存储未绑定";

    // ==================== web_fetch ====================
    public static final String WEB_DESCRIPTION =
            "抓取网页/接口并返回可读正文（HTML 会自动去掉 script/style/标签，只留文本）。"
                    + " 优先用它代替 `bash curl`：它会把 HTTP 状态码如实回传，域名不可达会直接报错而不是静默返回空。"
                    + " 适合查文档、README、maven metadata、JSON 接口；正文过长会截断并提示。";
    public static final String WEB_SCHEMA = """
            {"type":"object","properties":{
              "url":{"type":"string","description":"http(s) 地址。禁止 file:// 等本地协议"},
              "max_chars":{"type":"integer","description":"正文最多保留字符数，默认 8000，上限 40000"},
              "timeout_ms":{"type":"integer","description":"超时毫秒，默认 15000，上限 60000"},
              "mode":{"type":"string","enum":["text","html","status"],"description":"text=抽取正文(默认)；html=原始HTML(截断)；status=只探可达性"}},
             "required":["url"]}""";
    public static final String WEB_MISSING_URL = "缺少 url 参数";
    public static final String WEB_URL_UNPARSED = "URL 无法解析 (ERR_WEB_URL): ";
    public static final String WEB_SCHEME_DENIED = "只支持 http/https，拒绝 %s:// (ERR_WEB_SCHEME)。读本地文件请用 read_file。";
    public static final String WEB_PERM_DENIED = "该 URL 被权限策略拒绝 (ERR_WEB_DENIED)";
    public static final String WEB_UNREACHABLE_CACHE =
            "本机近期无法访问 %s (ERR_WEB_UNREACHABLE) %s\n换用可达来源，或直接用你已有的知识回答。";
    public static final String WEB_UNREACHABLE_TMPL =
            "请求失败 (ERR_WEB_UNREACHABLE): %s %s\nhost=%s 耗时 %dms"
                    + "。该域名在本机可能不可达——别再换 URL 反复试，改用可达来源或已有知识。";
    public static final String WEB_HTTP_ERR_TMPL =
            "HTTP %d (ERR_WEB_HTTP) %s\n响应片段: %s\n[提示] 4xx 多为路径/参数错，5xx 多为对方故障，都别再重试同一 URL。";
    public static final String WEB_STATUS_REACHABLE = " 可达";
    public static final String WEB_STATUS_DETAIL_TMPL = "HTTP %d · %dms · %d 字节 · content-type=%s";
    public static final String WEB_HEAD_TMPL = "HTTP %d · %dms · %dB · %s";
    public static final String WEB_EMPTY_BODY_TMPL =
            "正文为空（可能是纯脚本页面或需要 JS 渲染）。原始字节 %d，可改用 mode=html 看结构。";
    public static final String WEB_TRUNCATED_NOTE =
            "…（正文已截断，共 %d 字符，保留前 %d；需要更多可加大 max_chars 或换更精确的 URL）";

    // ==================== question ====================
    public static final String QUESTION_DESCRIPTION =
            "向人类提出澄清问题并等待回答。questions: [{question, header(≤30字符), options:[{label,description}], multiple}]"
                    + "。一次可提多个问题：交互端会把它们列在同一屏、逐题收集，**全部答完并点提交后才返回**"
                    + "（中途只答一部分不会放行）。所以相关的问题请一次问完，别拆成多次调用。";
    public static final String QUESTION_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"questions\":{\"type\":\"array\",\"items\":{\"type\":\"object\","
                    + "\"properties\":{\"question\":{\"type\":\"string\"},\"header\":{\"type\":\"string\"},"
                    + "\"options\":{\"type\":\"array\",\"items\":{\"type\":\"object\",\"properties\":"
                    + "{\"label\":{\"type\":\"string\"},\"description\":{\"type\":\"string\"}}}},\"multiple\":{\"type\":\"boolean\"}},"
                    + "\"required\":[\"question\"]}}},\"required\":[\"questions\"]}";
    public static final String QUESTION_NO_GATEWAY = "question 网关未绑定（交互入口才启用）";
    public static final String QUESTION_ANSWERED_HEADER = "User has answered:\n";
    public static final String QUESTION_NO_ANSWER = "(无回答)";
    /** 部分未答说明：%d = 未答题数，%d = 总题数。 */
    public static final String QUESTION_PARTIAL_NOTE
            = "\n注意：其中 %d/%d 题没有得到回答，请就这些点自行给出保守假设并明确告知用户，不要当作已确认。";
    public static final String QUESTION_DENIED_OR_TIMEOUT = "提问被拒绝或超时，请基于已有信息决策或优雅收尾";

    // ==================== read_skill ====================
    public static final String SKILL_DESCRIPTION =
            "加载指定技能的完整操作指南（SKILL.md 正文）。先查 system 中的技能清单再按需调用。"
                    + "正文引用的 scripts/ 脚本用 bash 直接执行即可，不要先读脚本源码——只有要修改脚本时才读。";
    public static final String SKILL_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"name\":{\"type\":\"string\"}},\"required\":[\"name\"]}";
    public static final String SKILL_LIST_MODE_PREFIX = "list 模式:\n";
    /** 技能正文 XML 包裹：%s = name，%s = 技能目录绝对路径，%s = 正文。
     *  dir 必须给：全局 ~/.harness/skills 与项目 .harness/skills 同名时项目覆盖全局（SkillLoader.discover
     *  的 put 顺序），只给 name 会让 Agent 猜错 scripts/ 路径而静默跑到另一个 scope 的旧脚本。 */
    public static final String SKILL_CONTENT_WRAP =
            "<skill_content name=\"%s\" dir=\"%s\">\n%s\n</skill_content>";
    /** 正文尾部一行指引：%s = 技能目录绝对路径。相对路径歧义是 A 要修的真 bug，故显式声明基准。 */
    public static final String SKILL_DIR_FOOTER =
            "\n<skill_dir>%s</skill_dir><!-- 正文相对路径(scripts/、references/)以此为基准；"
                    + "references/ 按需 read_file 不预读，scripts/ 仅在要改脚本时读 -->";
    public static final String SKILL_NOT_FOUND = "技能不存在: %s。可用: %s";

    // ==================== registry 统一错误（发给模型） ====================
    public static final String REG_UNKNOWN_TOOL = "未知工具: '%s'。可用工具: %s。请重写调用。";
    public static final String REG_BAD_ARGS = "参数不是合法 JSON: %s。请重写输入使其满足工具 schema。";
    public static final String REG_PANIC = "工具执行异常: %s";

    // ==================== Truncate 落盘指引（发给模型） ====================
    /** head 截断标记：%d = 被截行数。 */
    public static final String TRUNCATE_HEAD_MARK = "\n...%d 行已截断...";
    /** 落盘指引。 */
    public static final String TRUNCATE_SAVED_TO = "\nFull output saved to: %s"
            + "\n用 grep 工具传 path=该文件 搜关键片段（别整读），或 read_file 带 offset 续读。";

    private ToolPrompts() {
    }
}
