package dev.harnessj.multiinput;

/**
 * 语音识别 SPI：把一段音频转成文字。
 *
 * <p>本模块只做「输入设备 → prompt 文本」，完全不碰 engine：识别结果最终走既有的
 * {@code POST /api/run}，所以 AgentEngine 对语音毫无感知。[详细设计 §2 分层即模块]
 */
public interface AsrEngine {

    /**
     * 引擎名（写日志/回给前端，便于排障）。
     */
    String name();

    /**
     * 是否可用（缺 key / 缺二进制时返回 false，并给出原因）。
     */
    Status status();

    /**
     * @param audio 音频原始字节（webm/ogg/mp3/wav…，实现内部自行归一化）
     * @param mime  上传的 content-type，可空
     * @param lang  语言提示（zh/en/auto），可空
     * @return 识别出的文字（可能为空串）
     * @throws AsrException 上游错误、超时、格式不支持
     */
    String transcribe(byte[] audio, String mime, String lang) throws AsrException;

    /**
     * 可用性快照。
     */
    record Status(boolean ready, String engine, String model, String reason) {
        public static Status ok(String engine, String model) {
            return new Status(true, engine, model, "");
        }

        public static Status off(String engine, String reason) {
            return new Status(false, engine, "", reason);
        }
    }

    class AsrException extends RuntimeException {
        public AsrException(String msg) {
            super(msg);
        }
    }
}
