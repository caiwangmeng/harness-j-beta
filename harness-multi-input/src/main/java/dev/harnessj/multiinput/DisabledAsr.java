package dev.harnessj.multiinput;

/**
 * 没配好任何后端时的占位：状态明确不可用，调用给出可操作的提示，而不是静默失败。
 */
public final class DisabledAsr implements AsrEngine {

    private final String reason;

    public DisabledAsr() {
        this("未启用语音识别：设 HARNESS_ASR=qwen|whisper 并配好 key 或本地 whisper.cpp");
    }

    public DisabledAsr(String reason) {
        this.reason = reason;
    }

    @Override
    public String name() {
        return "disabled";
    }

    @Override
    public Status status() {
        return Status.off(name(), reason);
    }

    @Override
    public String transcribe(byte[] audio, String mime, String lang) {
        throw new AsrException(reason);
    }
}
