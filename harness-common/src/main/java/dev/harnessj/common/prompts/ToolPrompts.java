package dev.harnessj.common.prompts;

/**
 * 工具层发给模型的提示词：description、schema 与运行时指引/错误模板。
 * schema 中引用的默认值（默认 120、默认 2000 等）由调用处用 ToolDefaults 格式化，
 * 或直接使用本类提供的 SCHEMA_* 常量（已内嵌默认值文案）。
 */
public final class ToolPrompts {

    // ==================== bash ====================
    public static final String BASH_DESCRIPTION =
            "在绑定工作区目录下执行 shell 命令并返回合并的 stdout/stderr。命令失败会把错误原样返回以便你排障。"
                    + " 输出过长会保留尾部（错误多在结尾）并落盘给路径。";
    public static final String BASH_SCHEMA = """
            {"type":"object","properties":{
              "command":{"type":"string","description":"要在 bash 中执行的命令，支持 && 链式与管道。常驻服务请用 nohup ... & 转后台。"},
              "timeout":{"type":"integer","description":"可选超时秒数，默认 120"}},
             "required":["command"]}""";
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
            + "\n\n[提示] 若是常驻服务请转后台：nohup <cmd> > /tmp/x.log 2>&1 &";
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

    // ==================== read_file ====================
    public static final String READ_DESCRIPTION = "读取文本文件（带行号 N: 前缀）。截断时用 offset 续读。勿凭空猜路径。";
    public static final String READ_SCHEMA = """
            {"type":"object","properties":{
              "path":{"type":"string","description":"相对工作区或绝对路径"},
              "offset":{"type":"integer","description":"起始行，1-indexed，默认 1"},
              "limit":{"type":"integer","description":"读取行数，默认 2000"}},
             "required":["path"]}""";
    public static final String READ_MISSING_PATH = "缺少 path 参数";
    public static final String READ_FILE_NOT_FOUND_PREFIX = "文件不存在 (ERR_FILE_NOT_FOUND): ";
    public static final String READ_BINARY = "二进制文件，无法作为文本读取: ";
    /** 单行截断后缀。 */
    public static final String READ_LINE_TRUNCATED_SUFFIX = "... (line truncated to 2000 chars)";
    /** 总量截断提示头部。 */
    public static final String READ_OUTPUT_CAPPED = "\n(Output capped at 50 KB. Showing lines ";
    public static final String READ_SHOWING_LINES = "\n(Showing lines ";
    public static final String READ_USE_OFFSET_CONTINUE = ". Use offset=";
    public static final String READ_TO_CONTINUE = " to continue.)";
    /** 目录列举截断说明。 */
    public static final String READ_DIR_CAP_TMPL =
            "\n\n(共 %d 项，仅列前 %d 项%s。要精确找文件请用 bash `ls <dir> | grep <关键词>` 或 "
                    + "`find <dir> -maxdepth 2 -name '<glob>'`，别整目录读。)";
    public static final String READ_DIR_OUTSIDE_MARK = "：该目录在工作区外";
    public static final String READ_SUGGEST_HINT = "\n[提示] 你是想找: ";
    public static final String READ_SUGGEST_SUFFIX = " ?";
    public static final String READ_DIR_SUFFIX = "/ (directory)";

    // ==================== write_file ====================
    public static final String WRITE_DESCRIPTION = "创建或整体覆盖写入文件。局部改动请用 edit_file。";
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
            "精准字符串替换编辑。old_text 必须在文件中唯一（除非 replace_all）；失败请先 read_file 确认内容与缩进。";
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
    public static final String EDIT_STALE = "文件在批准后已被外部修改 (ERR_STALE_CONTENT)。请重新 read_file 后再编辑。";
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
            "向人类提出澄清问题并等待回答。questions: [{question, header(≤30字符), options:[{label,description}], multiple}]";
    public static final String QUESTION_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"questions\":{\"type\":\"array\",\"items\":{\"type\":\"object\","
                    + "\"properties\":{\"question\":{\"type\":\"string\"},\"header\":{\"type\":\"string\"},"
                    + "\"options\":{\"type\":\"array\",\"items\":{\"type\":\"object\",\"properties\":"
                    + "{\"label\":{\"type\":\"string\"},\"description\":{\"type\":\"string\"}}}},\"multiple\":{\"type\":\"boolean\"}},"
                    + "\"required\":[\"question\"]}}},\"required\":[\"questions\"]}";
    public static final String QUESTION_NO_GATEWAY = "question 网关未绑定（交互入口才启用）";
    public static final String QUESTION_ANSWERED_HEADER = "User has answered:\n";
    public static final String QUESTION_NO_ANSWER = "(无回答)";
    public static final String QUESTION_DENIED_OR_TIMEOUT = "提问被拒绝或超时，请基于已有信息决策或优雅收尾";

    // ==================== read_skill ====================
    public static final String SKILL_DESCRIPTION =
            "加载指定技能的完整操作指南（SKILL.md 正文）。先查 system 中的技能清单再按需调用。";
    public static final String SKILL_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"name\":{\"type\":\"string\"}},\"required\":[\"name\"]}";
    public static final String SKILL_LIST_MODE_PREFIX = "list 模式:\n";
    /** 技能正文 XML 包裹：%s = name，%s = 正文。 */
    public static final String SKILL_CONTENT_WRAP = "<skill_content name=\"%s\">\n%s\n</skill_content>";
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
            + "\n用 Grep 搜索该文件 / Read offset 续读，勿整体读入以免膨胀上下文。";

    private ToolPrompts() {
    }
}
