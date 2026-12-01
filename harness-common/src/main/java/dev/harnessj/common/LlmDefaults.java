package dev.harnessj.common;

/**
 * LLM 层默认值：HTTP 超时、重试、token 兜底、API 版本、错误归类等。
 * 所有默认值常量以 DEF_ 前缀。
 */
public final class LlmDefaults {

    /** limit==null 或未声明 output 上限时的默认 max output tokens。 */
    public static final int DEF_MAX_OUTPUT_TOKENS = 4_096;
    /** maxOutputTokens 封顶。[OC transform.ts:18] */
    public static final int DEF_MAX_OUTPUT_CAP = 32_000;
    /** HttpClient 连接超时（秒）。 */
    public static final int DEF_HTTP_CONNECT_TIMEOUT_SEC = 30;
    /** 单请求总超时（分钟）。 */
    public static final int DEF_HTTP_REQUEST_TIMEOUT_MIN = 10;
    /** Anthropic API 版本。 */
    public static final String DEF_ANTHROPIC_VERSION = "2023-06-01";
    /** Anthropic 端点路径后缀。 */
    public static final String DEF_ANTHROPIC_PATH = "/v1";
    /** Anthropic messages 端点。 */
    public static final String DEF_ANTHROPIC_MESSAGES = "/messages";
    /** OpenAI 兼容端点路径。 */
    public static final String DEF_OPENAI_CHAT_COMPLETIONS = "/chat/completions";
    /** 重试：最大尝试次数。 */
    public static final int DEF_RETRY_MAX_ATTEMPTS = 10;
    /** 重试：基础退避毫秒。 */
    public static final long DEF_RETRY_BASE_DELAY_MS = 500L;
    /** 重试：退避封顶毫秒。 */
    public static final long DEF_RETRY_MAX_DELAY_MS = 30_000L;
    /** 重试：指数退避位移钳制上限。 */
    public static final int DEF_RETRY_BACKOFF_SHIFT_CAP = 16;
    /** 错误体截断长度（字符）。 */
    public static final int DEF_ERROR_BODY_MAX_CHARS = 400;
    /** connection reset 归类用的伪状态码。 */
    public static final int DEF_PSEUDO_STATUS_RESET = 599;
    /** header timeout 归类用的伪状态码。 */
    public static final int DEF_PSEUDO_STATUS_TIMEOUT = 408;
    /** system 段 Anthropic cache_control 断点上限。 */
    public static final int DEF_SYSTEM_CACHE_POINTS = 3;
    /** 单请求 cache_control 断点总上限。 */
    public static final int DEF_MAX_CACHE_POINTS = 4;
    /** callId 缺失时合成前缀（anthropic）。 */
    public static final String DEF_CALL_ID_PREFIX_ANTHROPIC = "tu_";
    /** callId 缺失时合成前缀（openai 兼容）。 */
    public static final String DEF_CALL_ID_PREFIX_OPENAI = "call_";
    /** 中断退避原因串。 */
    public static final String DEF_INTERRUPTED_BACKOFF_REASON = "interrupted-during-backoff";

    private LlmDefaults() {
    }
}
