package dev.harnessj.multiinput;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 离线单测：只验请求体结构、响应解析与后端选择逻辑，不打网络。
 */
class AsrEngineTest {

    @Test
    void qwenPayloadShapeAndParsing() {
        byte[] wav = "RIFFxxxxWAVEfmt ".getBytes(StandardCharsets.UTF_8);
        String body = QwenAsr.buildBody(wav, "zh", "qwen3-asr-flash");
        assertTrue(body.contains("\"model\":\"qwen3-asr-flash\""), body.substring(0, 120));
        assertTrue(body.contains("\"type\":\"input_audio\""));
        assertTrue(body.contains("data:audio/wav;base64,"));
        assertTrue(body.contains("\"language\":\"zh\""));
        assertTrue(body.contains("\"enable_itn\":true"));

        assertEquals("今天天气不错", QwenAsr.extract(
                "{\"choices\":[{\"message\":{\"content\":\"今天天气不错\"}}]}"));
        assertEquals("hello world", QwenAsr.extract(
                "{\"choices\":[{\"message\":{\"content\":[{\"text\":\"hello \"},{\"text\":\"world\"}]}}]}"));
        assertThrows(AsrEngine.AsrException.class,
                () -> QwenAsr.extract("{\"error\":{\"message\":\"model not found\"}}"));
    }

    @Test
    void baseUrlDerivation() {
        assertEquals("https://token-plan.cn-beijing.maas.aliyuncs.com/compatible-mode/v1",
                QwenAsr.deriveCompatibleBase("https://token-plan.cn-beijing.maas.aliyuncs.com/apps/anthropic/v1"));
        assertEquals("https://dashscope.aliyuncs.com/compatible-mode/v1",
                QwenAsr.deriveCompatibleBase(null));
    }

    @Test
    void factorySelection() {
        Map<String, String> cfg = new HashMap<>();
        cfg.put("HARNESS_API_KEY", "sk-test");
        cfg.put("HARNESS_BASE_URL", "https://token-plan.cn-beijing.maas.aliyuncs.com/apps/anthropic/v1");
        assertEquals("qwen-asr", AsrFactory.fromEnv(cfg::get).name());

        cfg.put("HARNESS_ASR", "off");
        assertEquals("disabled", AsrFactory.fromEnv(cfg::get).name());

        cfg.put("HARNESS_ASR", "whisper");
        assertEquals("whisper-cpp", AsrFactory.fromEnv(cfg::get).name());

        Map<String, String> empty = new HashMap<>();
        AsrEngine d = AsrFactory.fromEnv(empty::get);
        assertFalse(d.status().ready(), "无 key 且无 whisper 时应报不可用，而不是假装能识别");
        assertThrows(AsrEngine.AsrException.class, () -> d.transcribe(new byte[]{1}, "audio/wav", "zh"));
    }

    @Test
    void whisperCommandLineUsesCpuNoGpuAndSimplifiedPrompt() {
        java.nio.file.Path wav = java.nio.file.Path.of("/tmp/x.wav");
        WhisperCppAsr w = new WhisperCppAsr(new WhisperCppAsr.Options(
                "/opt/whisper-cli", "/opt/ggml-small-q5_1.bin", "zh", 2, false, WhisperCppAsr.DEFAULT_PROMPT));
        java.util.List<String> cmd = w.command(wav, null);
        assertTrue(cmd.contains("-ng"), "默认必须禁 GPU：" + cmd);
        assertTrue(cmd.contains("-np") && cmd.contains("-t") && cmd.contains("2"));
        assertTrue(cmd.indexOf("-l") + 1 < cmd.size() && "zh".equals(cmd.get(cmd.indexOf("-l") + 1)));
        assertTrue(cmd.contains("--prompt"));
        assertTrue(w.command(wav, "en").contains("en"));
        assertTrue(w.command(wav, null).contains("zh"));
        // GPU 开关打开时不再传 -ng
        assertFalse(new WhisperCppAsr(new WhisperCppAsr.Options("b", "m", "zh", 2, true, null))
                .command(wav, null).contains("-ng"));
    }

    @Test
    void whisperOutputCleanupAndWavDuration() {
        assertEquals("第一句 第二句", WhisperCppAsr.clean(
                "[00:00:00.000 --> 00:00:02.000]   第一句\n[00:00:02.000 --> 00:00:04.000]   第二句"));
        assertEquals("今天天气不错,我想测试一下离线语音识别。请把这段话转成文字。",
                WhisperCppAsr.clean("[00:00:00.000 --> 00:00:05.000]  今天天气不错,我想测试一下离线语音识别。\n"
                        + "[00:00:05.000 --> 00:00:07.400]  请把这段话转成文字。\n"
                        + "whisper_print_progress_callback: progress = 100%"));

        byte[] wav = new byte[44 + 16000 * 2];  // 44 字节假设头 + 1 秒 16k/16bit/mono
        System.arraycopy("RIFF".getBytes(), 0, wav, 0, 4);
        System.arraycopy("WAVE".getBytes(), 0, wav, 8, 4);
        int byteRate = 32000;
        wav[28] = (byte) byteRate;
        wav[29] = (byte) (byteRate >> 8);
        wav[30] = (byte) (byteRate >> 16);
        wav[31] = (byte) (byteRate >> 24);
        assertEquals(1.0, Audio.seconds(wav), 0.01);
    }
}
