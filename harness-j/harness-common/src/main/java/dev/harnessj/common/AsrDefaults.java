package dev.harnessj.common;

/**
 * ASR / 多输入层默认值。
 */
public final class AsrDefaults {

    /** 音频上限（字节）。 */
    public static final int DEF_AUDIO_MAX_BYTES = 32 * 1024 * 1024;
    /** 后端选择默认值。 */
    public static final String DEF_ASR_BACKEND = "auto";
    /** Qwen ASR 模型名。 */
    public static final String DEF_QWEN_ASR_MODEL = "qwen-audio-3.0-asr-flash";
    /** 语言提示默认值。 */
    public static final String DEF_ASR_LANG = "auto";
    /** whisper 本地转写语言。 */
    public static final String DEF_WHISPER_LANG = "zh";
    /** 请求协议形态默认值。 */
    public static final String DEF_ASR_STYLE = "openai";
    /** whisper 线程数默认值。 */
    public static final int DEF_WHISPER_THREADS = 2;
    /** HttpClient 连接超时（秒）。 */
    public static final int DEF_ASR_CONNECT_TIMEOUT_SEC = 15;
    /** 单段录音时长上限（秒）。 */
    public static final int DEF_ASR_MAX_SECONDS = 120;
    /** 请求超时（秒）。 */
    public static final int DEF_ASR_REQUEST_TIMEOUT_SEC = 60;
    /** whisper 执行超时（秒）。 */
    public static final int DEF_WHISPER_RUN_TIMEOUT_SEC = 300;
    /** ffmpeg 探活超时（秒）。 */
    public static final int DEF_FFMPEG_PROBE_TIMEOUT_SEC = 5;
    /** ffmpeg 转换超时（秒）。 */
    public static final int DEF_FFMPEG_CONVERT_TIMEOUT_SEC = 60;
    /** 采样率。 */
    public static final int DEF_AUDIO_SAMPLE_RATE = 16000;
    /** 声道数。 */
    public static final int DEF_AUDIO_CHANNELS = 1;
    /** WAV 头长度（字节）。 */
    public static final int DEF_WAV_HEADER_BYTES = 44;
    /** 错误摘要截断长度（字符）。 */
    public static final int DEF_ASR_BRIEF_CHARS = 300;
    /** DashScope 兼容端点兜底 base。 */
    public static final String DEF_DASHSCOPE_COMPAT_BASE = "https://dashscope.aliyuncs.com/compatible-mode/v1";
    /** 兼容路径后缀。 */
    public static final String DEF_COMPAT_SUFFIX = "/compatible-mode/v1";
    /** OpenAI 端点后缀。 */
    public static final String DEF_CHAT_COMPLETIONS_PATH = "/chat/completions";
    /** DashScope 原生端点。 */
    public static final String DEF_DASHSCOPE_NATIVE_PATH = "/api/v1/services/aigc/multimodal-generation/generation";
    /** 标准错误排空线程名。 */
    public static final String DEF_ASR_STDERR_THREAD = "harness-audio-stderr";
    /** 排空 join 超时（毫秒）。 */
    public static final long DEF_ASR_DRAIN_JOIN_MS = 2000L;
    /** 临时音频前缀。 */
    public static final String DEF_TEMP_AUDIO_PREFIX = "harness-asr-";
    /** 临时音频后缀。 */
    public static final String DEF_TEMP_AUDIO_SUFFIX = ".wav";
    /** 引擎名。 */
    public static final String DEF_NAME_QWEN = "qwen-asr";
    public static final String DEF_NAME_WHISPER = "whisper-cpp";
    public static final String DEF_NAME_DISABLED = "disabled";

    private AsrDefaults() {
    }
}
