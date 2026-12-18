package dev.harnessj.common.prompts;

/**
 * ASR（语音识别）相关提示词。
 */
public final class AsrPrompts {

    /** whisper 默认 prompt（影响简体输出/错字率）。 */
    public static final String WHISPER_DEFAULT_PROMPT = "以下是简体中文的普通话录音转写。";

    /** Qwen ASR DashScope 原生形态的 system 提示词。 */
    public static final String QWEN_ASR_SYSTEM =
            "你是语音转写器。只输出听到的原文，不要解释、不要标点推测、不要翻译。";

    /** ASR 未启用原因。 */
    public static final String ASR_DISABLED_REASON =
            "未启用语音识别：设 HARNESS_ASR=qwen|whisper 并配好 key 或本地 whisper.cpp";

    /** 网关拒收音频诊断。 */
    public static final String QWEN_GATEWAY_REJECT_HINT =
            "网关拒收音频载荷。若为百炼 key，请确认模型支持音频输入，或改用 /api-ws/v1/realtime。";

    private AsrPrompts() {
    }
}
