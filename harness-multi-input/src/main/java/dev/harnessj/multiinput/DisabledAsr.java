package dev.harnessj.multiinput;

import dev.harnessj.common.AsrDefaults;
import dev.harnessj.common.prompts.AsrPrompts;

/**
 * 没配好任何后端时的占位：状态明确不可用，调用给出可操作的提示，而不是静默失败。
 */
public final class DisabledAsr implements AsrEngine {

    private final String reason;

    public DisabledAsr() {
        this(AsrPrompts.ASR_DISABLED_REASON);
    }

    public DisabledAsr(String reason) {
        this.reason = reason;
    }

    @Override
    public String name() {
        return AsrDefaults.DEF_NAME_DISABLED;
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
