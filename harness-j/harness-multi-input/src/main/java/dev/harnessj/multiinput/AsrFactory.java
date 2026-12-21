package dev.harnessj.multiinput;

import dev.harnessj.common.AsrDefaults;
import dev.harnessj.common.RepoPaths;
import java.util.function.Function;

/**
 * 按配置挑一个可用的 ASR 后端。
 *
 * <p>优先级：{@code HARNESS_ASR} 显式指定 &gt; 云端 Qwen ASR（有 key 就能用）&gt; 本地 whisper.cpp
 * &gt; DisabledAsr（带原因，前端会把 🎤 置灰并把原因显示在 tooltip 里）。
 *
 * <p>可测性：配置通过 {@link Function} 注入，单测不必碰真实环境变量。
 */
public final class AsrFactory {

    private AsrFactory() {
    }

    public static AsrEngine fromEnv(Function<String, String> cfg) {
        String pick = nz(cfg.apply("HARNESS_ASR"), AsrDefaults.DEF_ASR_BACKEND).toLowerCase();
        String key = nz(cfg.apply("HARNESS_ASR_KEY"), cfg.apply("HARNESS_API_KEY"));
        String base = nz(cfg.apply("HARNESS_ASR_BASE_URL"),
                QwenAsr.deriveCompatibleBase(cfg.apply("HARNESS_BASE_URL")));
        String model = nz(cfg.apply("HARNESS_ASR_MODEL"), AsrDefaults.DEF_QWEN_ASR_MODEL);
        String lang = nz(cfg.apply("HARNESS_ASR_LANG"), AsrDefaults.DEF_ASR_LANG);

        String style = nz(cfg.apply("HARNESS_ASR_STYLE"), AsrDefaults.DEF_ASR_STYLE);
        AsrEngine qwen = new QwenAsr(base, key, model, style);
        // 用户显式给的路径也支持 ~ 前缀：配置文件里写 "~/soft/whisper-cli" 换账号才不用改
        AsrEngine whisper = new WhisperCppAsr(new WhisperCppAsr.Options(
                nz(RepoPaths.expandHome(cfg.apply("HARNESS_WHISPER_BIN")), WhisperCppAsr.findBin()),
                nz(RepoPaths.expandHome(cfg.apply("HARNESS_WHISPER_MODEL")), WhisperCppAsr.findModel()),
                AsrDefaults.DEF_ASR_LANG.equals(lang) ? AsrDefaults.DEF_WHISPER_LANG : lang,
                num(nz(cfg.apply("HARNESS_WHISPER_THREADS"), String.valueOf(AsrDefaults.DEF_WHISPER_THREADS)), AsrDefaults.DEF_WHISPER_THREADS),
                "1".equals(nz(cfg.apply("HARNESS_WHISPER_GPU"), "0")),
                nz(cfg.apply("HARNESS_WHISPER_PROMPT"), WhisperCppAsr.DEFAULT_PROMPT)));


        switch (pick) {
            case "off", "none", "disabled":
                return new DisabledAsr("HARNESS_ASR=off（语音输入已关闭）");
            case "qwen", "dashscope", "openai-compat":
                return qwen;
            case "whisper", "local":
                return whisper;
            default:
                if (qwen.status().ready()) return qwen;
                if (whisper.status().ready()) return whisper;
                return new DisabledAsr("没有可用 ASR 后端：缺 HARNESS_ASR_KEY/HARNESS_API_KEY，"
                        + "且本机未装 whisper.cpp（brew install whisper-cpp）");
        }
    }

    private static String nz(String v, String def) {
        return v == null || v.isBlank() ? def : v.trim();
    }

    private static int num(String v, int def) {
        try {
            return Integer.parseInt(v.trim());
        } catch (Exception bad) {
            return def;
        }
    }
}
