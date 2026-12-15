package dev.harnessj.common;

/**
 * CLI / 装配层默认值：provider、模型名、端点、端口、SSE 等。
 */
public final class CliDefaults {

    /** 默认 provider。 */
    public static final String DEF_PROVIDER = "auto";
    // ---- 模型配置（opencode 全局 JSON 风格）----
    /** 配置文件名。 */
    public static final String DEF_CONFIG_FILE = "harness.json";
    /** 配置文件名（带注释的 jsonc 写法）。 */
    public static final String DEF_CONFIG_FILE_ALT = "harness.jsonc";
    /** 配置文件路径环境变量名。 */
    public static final String DEF_CONFIG_ENV = "HARNESS_CONFIG";
    /** 内联配置 JSON 环境变量名（最高优先级）。 */
    public static final String DEF_CONFIG_CONTENT_ENV = "HARNESS_CONFIG_CONTENT";
    /** 全局配置目录（相对 HOME）。 */
    public static final String DEF_GLOBAL_CONFIG_DIR = ".harness/config";
    /** 全局配置相对 HOME 的路径。 */
    public static final String DEF_GLOBAL_CONFIG = ".harness/config/harness.json";
    /** 全局配置旧名（设计文档 §9 的 config.json，一并兼容）。 */
    public static final String DEF_GLOBAL_CONFIG_ALT = ".harness/config/config.json";
    /** 旧 XDG 全局配置路径（迁移前兼容，只读不改）。 */
    public static final String DEF_GLOBAL_CONFIG_LEGACY = ".config/harness/harness.json";
    /** 项目配置相对工作目录的目录。 */
    public static final String DEF_PROJECT_CONFIG_DIR = "config";
    /** 项目配置可放在数据目录内（与 .harness/mcp.json 同处）。 */
    public static final String DEF_CONFIG_DIR = ".harness";
    /** anthropic 协议标识。 */
    public static final String PROTOCOL_ANTHROPIC = "anthropic";
    /** openai 兼容协议标识。 */
    public static final String PROTOCOL_OPENAI = "openai";
    /** mock 协议标识（无网络演示）。 */
    public static final String PROTOCOL_MOCK = "mock";
    /** anthropic 默认模型名。 */
    public static final String DEF_MODEL_ANTHROPIC = "claude-sonnet-4-5";
    /** openai 兼容默认模型名。 */
    public static final String DEF_MODEL_OPENAI_COMPAT = "glm-4-plus";
    /** anthropic base url。 */
    public static final String DEF_BASE_URL_ANTHROPIC = "https://api.anthropic.com";
    /** openai base url。 */
    public static final String DEF_BASE_URL_OPENAI = "https://api.openai.com/v1";
    /** 智谱兼容端点。 */
    public static final String DEF_BASE_URL_ZHIPU = "https://open.bigmodel.cn/api/paas/v4";
    /** mock 模型名。 */
    public static final String DEF_MOCK_MODEL = "mock-model";
    /** 默认数据目录名。 */
    public static final String DEF_DATA_DIR = ".harness";
    /** 模型限额简表：claude 系 context/output。 */
    public static final int DEF_LIMIT_CLAUDE_CONTEXT = 200_000;
    public static final int DEF_LIMIT_CLAUDE_OUTPUT = 8_192;
    /** 模型限额简表：gpt-4.1/o3 context/output。 */
    public static final int DEF_LIMIT_GPT_CONTEXT = 128_000;
    public static final int DEF_LIMIT_GPT_OUTPUT = 16_384;
    /** 模型限额简表：deepseek context/output。 */
    public static final int DEF_LIMIT_DEEPSEEK_CONTEXT = 64_000;
    public static final int DEF_LIMIT_DEEPSEEK_OUTPUT = 8_192;
    /** 模型限额简表：未匹配时 context/output。 */
    public static final int DEF_LIMIT_DEFAULT_CONTEXT = 128_000;
    public static final int DEF_LIMIT_DEFAULT_OUTPUT = 8_192;
    /** 配置里 provider 声明了 baseURL 但协议未定时的猜测用 anthropic 端点特征。 */
    public static final String DEF_ANTHROPIC_URL_HINT = "anthropic";
    /** SQLite 文件名。 */
    public static final String DEF_DB_FILE = "harness.db";
    /** 提问等待超时（毫秒）。 */
    public static final long DEF_QUESTION_TIMEOUT_MS = 120_000L;
    /** 引擎运行超时（毫秒）。 */
    public static final long DEF_RUN_TIMEOUT_MS = 120_000L;

    // ---- serve ----
    /** serve 默认端口。 */
    public static final int DEF_SERVE_PORT = 48080;
    /** web 目录环境变量名。 */
    public static final String DEF_WEB_DIR_ENV = "HARNESS_WEB_DIR";
    /**
     * 工作区环境变量名（serve 装配级默认工作目录）。
     * <p>不指定时只能回落 {@code user.dir}＝启动那一刻 shell 的 pwd，于是「从家目录误启动一次」
     * 会让之后每个新建会话都落在 /Users/apple（实测踩过）。脚本侧用它把意图显式传进来。
     */
    public static final String DEF_WORK_DIR_ENV = "HARNESS_WORK_DIR";
    /** 工作区环境变量名（历史别名，与 harness-j-log 保持一致，优先级低于 HARNESS_WORK_DIR）。 */
    public static final String DEF_WORKSPACE_ENV = "HARNESS_WORKSPACE";
    /** web 目录推断的兄弟路径。 */
    public static final String DEF_WEB_DIR_SIBLING = "harness-front/harness-h5";
    /** web 目录绝对兜底路径。 */
    public static final String DEF_FALLBACK_WEB_DIR = "/Users/apple/soft/ai/harness-front/harness-h5";
    /** SSE 握手事件。 */
    public static final String DEF_SSE_HELLO = "data: {\"type\":\"Hello\"}\n\n";
    /** SSE 心跳注释。 */
    public static final String DEF_SSE_BEAT = ": beat\n\n";
    /** 子会话过滤前缀。 */
    public static final String DEF_SUB_SESSION_PREFIX = "sub-";
    /** Web 会话 id 前缀。 */
    public static final String DEF_WEB_SESSION_PREFIX = "web-";
    /** SSE 队列容量。 */
    public static final int DEF_SSE_QUEUE_SIZE = 2000;
    /** SSE 空闲超时（毫秒）。 */
    public static final int DEF_SSE_IDLE_TIMEOUT_MS = 300_000;
    /** SSE 心跳/轮询间隔（秒）。 */
    public static final int DEF_SSE_POLL_SEC = 10;

    // ---- Main ----
    /** bench 默认轮数。 */
    public static final int DEF_BENCH_TURNS = 8;
    /** 会话 id 兜底前缀。 */
    public static final String DEF_SESSION_ID_PREFIX = "default-";
    /** CLI 会话 id 派生前缀。 */
    public static final String DEF_CLI_SESSION_PREFIX = "cli-";
    /** 会话 id 派生取 hex 字节数。 */
    public static final int DEF_CLI_SESSION_BYTES = 6;
    /** REPL stdin EOF 轮询间隔（毫秒）。 */
    public static final int DEF_STDIN_POLL_MS = 100;
    /** headless 泵 stdin 轮询间隔（毫秒）。 */
    public static final int DEF_PUMP_POLL_MS = 50;
    /** 审批 decision 默认值。 */
    public static final String DEF_APPROVE_DECISION = "reject";

    private CliDefaults() {
    }
}
