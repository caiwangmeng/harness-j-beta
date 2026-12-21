package dev.harnessj.multiinput;

import dev.harnessj.common.AsrDefaults;
import dev.harnessj.common.RepoPaths;
import dev.harnessj.common.prompts.AsrPrompts;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 本地离线兜底：whisper.cpp 命令行（{@code whisper-cli} / {@code whisper-cpp} / {@code main}）。
 *
 * <p>无 key、无网、无隐私外泄。两个本机实测出来的坑已固化在默认值里：
 * <ul>
 *   <li>老 Intel 核显走 Metal 反而奇慢（7.4s 音频 167s），故默认加 {@code -ng}；关掉后 24s；</li>
 *   <li>{@code -l zh} 常吐繁体，加一句简体 initial prompt 后转成简体且更少错字。</li>
 * </ul>
 * 双核机器上 {@code -t} 超过物理核数无收益（实测 t=2/3/4 都是 ~25s）。
 */
public final class WhisperCppAsr implements AsrEngine {

    public static final String DEFAULT_PROMPT = AsrPrompts.WHISPER_DEFAULT_PROMPT;
    private static final Pattern TS = Pattern.compile("^\\s*\\[\\d\\d:\\d\\d:\\d\\d\\.\\d{3}\\s*-->.*]\\s*");
    private static final List<String> BIN_CANDIDATES = List.of("whisper-cli", "whisper-cpp", "main");
    /** 模型文件名优先级：量化 small → small → base（base 只在没有 small 时聊胜于无）。 */
    private static final List<String> MODEL_NAMES =
            List.of("ggml-small-q5_1.bin", "ggml-small.bin", "ggml-base.bin");
    /**
     * 模型候选路径（{@code ~} 由 {@link RepoPaths#expandHome} 展开，因此不含任何账号/机器专有信息）。
     *
     * <p>次序即"通用约定优先"：先官方缓存目录，再本机 whisper.cpp 自带 models/（跟着二进制走，
     * 换机器只要装法一样就命中），最后才是"某台机器上个人爱放的目录"这类经验项——它们存在就用，
     * 不存在自然跳过，所以留着无害，但绝不能再是写死的 /Users/xxx。
     * 私有布局用 {@code HARNESS_WHISPER_MODEL} 显式指定更稳，候选表只覆盖通用装法。
     */
    private static final List<String> MODEL_CANDIDATES = List.of(
            "~/.cache/whisper/ggml-small-q5_1.bin",
            "~/.cache/whisper/ggml-small.bin",
            "~/.cache/whisper/ggml-base.bin",
            "~/Library/Application Support/harness/models/ggml-small-q5_1.bin",   // macOS 规范位置
            "~/.local/share/harness/models/ggml-small-q5_1.bin",                  // Linux/XDG 规范位置
            "~/harness/models/ggml-small-q5_1.bin",
            "~/models/ggml-small-q5_1.bin",
            "~/.harness/models/ggml-small-q5_1.bin",
            "/usr/local/share/whisper/ggml-small.bin",
            "/opt/homebrew/share/whisper/ggml-small.bin",
            "/usr/local/models/ggml-small.bin",
            "/opt/homebrew/models/ggml-small.bin");
    /** 与 whisper-cli 同工程的模型目录（源码构建的通用布局：{@code <bin>/../../models}）。 */
    private static final List<String> BIN_REL_MODEL_DIRS = List.of("../../models", "../models");
    private final Options o;

    public WhisperCppAsr(Options o) {
        this.o = o;
    }

    public static String findBin() {
        String env = System.getenv("HARNESS_WHISPER_BIN");
        if (env != null) {
            Path p = RepoPaths.expandHomePath(env);   // 允许 "~/soft/whisper-cli"，换账号不用改
            if (p != null && Files.isExecutable(p)) return p.toString();
        }
        String path = System.getenv("PATH");
        String exe = RepoPaths.isWindows() ? ".exe" : "";
        for (String name : BIN_CANDIDATES) {
            if (path == null) continue;
            // 分隔符按平台：Windows 是 ';'，硬写 ':' 会让整条 PATH 变成一个不存在的目录
            for (String dir : path.split(File.pathSeparator)) {
                if (dir.isBlank()) continue;
                Path f = Path.of(dir, name + exe);
                if (Files.isExecutable(f)) return f.toString();
            }
        }
        return null;
    }

    public static String findModel() {
        String env = System.getenv("HARNESS_WHISPER_MODEL");
        if (env != null) {
            Path p = RepoPaths.expandHomePath(env);
            if (p != null && Files.isRegularFile(p)) return p.toString();
        }
        // 先跟着二进制找 models/：装在同一处的人，换机器不用重新配模型路径
        String bin = findBin();
        if (bin != null) {
            Path b = Path.of(bin).toAbsolutePath().normalize().getParent();
            for (String rel : BIN_REL_MODEL_DIRS) {
                if (b == null) break;
                Path dir = b.resolve(rel).normalize();
                for (String name : MODEL_NAMES) {
                    Path f = dir.resolve(name);
                    if (Files.isRegularFile(f)) return f.toString();
                }
            }
        }
        for (String tpl : MODEL_CANDIDATES) {
            Path p = RepoPaths.expandHomePath(tpl);
            if (p != null && Files.isRegularFile(p)) return p.toString();
        }
        return null;
    }

    /**
     * 剥掉时间戳行前缀、进度行与静音标记。
     */
    static String clean(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder();
        for (String line : raw.split("\n")) {
            String l = TS.matcher(line).replaceAll("").trim();
            if (l.isEmpty() || l.startsWith("(") || l.contains("whisper_print_progress")
                    || l.startsWith("progress") || l.startsWith("*") || l.startsWith("-->")) continue;
            if (sb.length() > 0 && needsSpace(sb.charAt(sb.length() - 1))) sb.append(' ');
            sb.append(l);
        }
        return sb.toString().trim();
    }

    private static boolean needsSpace(char last) {
        return "，。！？；：、,.;:!?）)".indexOf(last) < 0;
    }

    @Override
    public String name() {
        return AsrDefaults.DEF_NAME_WHISPER;
    }

    @Override
    public Status status() {
        if (o.bin() == null || !Files.isExecutable(Path.of(o.bin()))) {
            return Status.off(name(), "未找到 whisper.cpp（git clone whisper.cpp && make，"
                    + "并设 HARNESS_WHISPER_BIN 指向 whisper-cli）");
        }
        if (o.model() == null || !Files.isRegularFile(Path.of(o.model()))) {
            return Status.off(name(), "未找到 ggml 模型（设 HARNESS_WHISPER_MODEL 指向 ggml-*.bin）");
        }
        return Status.ok(name(), "ggml " + Path.of(o.model()).getFileName() + " @ " + o.threads() + " 线程");
    }

    /**
     * 拼命令行（包内可见便于断言）。
     */
    List<String> command(Path wav, String langHint) {
        List<String> c = new ArrayList<>(List.of(o.bin(), "-m", o.model(), "-f", wav.toString(),
                "-l", langHint == null || langHint.isBlank() || "auto".equals(langHint) ? o.lang() : langHint,
                "-np", "-t", String.valueOf(Math.max(1, o.threads()))));
        if (!o.gpu()) c.add("-ng");
        if (o.prompt() != null && !o.prompt().isBlank()) c.addAll(List.of("--prompt", o.prompt()));
        return c;
    }

    @Override
    public String transcribe(byte[] audio, String mime, String langHint) throws AsrException {
        if (audio == null || audio.length == 0) throw new AsrException("空音频");
        Status st = status();
        if (!st.ready()) throw new AsrException(st.reason());
        byte[] wav = Audio.toWav16kMono(audio);
        Path f = Audio.tempWav(wav);
        try {
            byte[] out = Audio.run(command(f, langHint), null, AsrDefaults.DEF_WHISPER_RUN_TIMEOUT_SEC);
            if (out == null) throw new AsrException("whisper 执行失败或超时（" + o.bin() + "）");
            return clean(new String(out));
        } finally {
            try {
                Files.deleteIfExists(f);
            } catch (Exception ignore) {
            }
        }
    }

    /**
     * 全部来自配置，便于单测（见 AsrFactory）。
     */
    public record Options(String bin, String model, String lang, int threads, boolean gpu, String prompt) {
    }
}
