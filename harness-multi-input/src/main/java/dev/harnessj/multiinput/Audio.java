package dev.harnessj.multiinput;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 音频归一化：浏览器的 MediaRecorder 给的是 webm/opus（Safari 是 mp4/aac），
 * 各家 ASR 最稳的输入是 16kHz 单声道 16bit WAV，故统一用 ffmpeg 走一遍管道。
 *
 * <p>无 ffmpeg 时直接透传原字节（DashScope 侧也收 opus/mp3，能少一个外部依赖）。
 */
public final class Audio {

    /**
     * 上限：60 秒 16k 单声道 16bit ≈ 1.9MB；这里给足余量防大文件灌爆内存。
     */
    public static final int MAX_BYTES = 32 * 1024 * 1024;

    private Audio() {
    }

    public static boolean hasFfmpeg() {
        return run(List.of("ffmpeg", "-version"), null, 5) != null;
    }

    /**
     * 转成 16k 单声道 wav；失败或无 ffmpeg 时返回原字节。
     */
    public static byte[] toWav16kMono(byte[] src) {
        if (src == null || src.length == 0 || src.length > MAX_BYTES) return src;
        if (looksLikeWav(src)) return src;
        byte[] out = run(List.of("ffmpeg", "-hide_banner", "-loglevel", "error",
                "-i", "pipe:0", "-vn", "-ac", "1", "-ar", "16000", "-f", "wav", "pipe:1"), src, 60);
        return out != null && out.length > 44 ? out : src;
    }

    /**
     * 粗略时长估算（仅 WAV 可信；其它格式返回 -1，交给上游按字节数兜底）。
     */
    public static double seconds(byte[] wav) {
        if (!looksLikeWav(wav) || wav.length < 44) return -1;
        int byteRate = (wav[28] & 0xff) | (wav[29] & 0xff) << 8 | (wav[30] & 0xff) << 16 | (wav[31] & 0xff) << 24;
        return byteRate <= 0 ? -1 : (wav.length - 44) / (double) byteRate;
    }

    private static boolean looksLikeWav(byte[] b) {
        return b != null && b.length > 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'A' && b[10] == 'V' && b[11] == 'E';
    }

    /**
     * 跑一条命令，stdin 喂 input，返回 stdout；任何失败返回 null（本模块绝不抛给主流程）。
     */
    static byte[] run(List<String> cmd, byte[] input, int timeoutSec) {
        Process p;
        try {
            p = new ProcessBuilder(new ArrayList<>(cmd)).redirectErrorStream(false).start();
        } catch (IOException missingOrBadCmd) {
            return null;
        }
        final Process proc = p;
        try {
            if (input != null) {
                try (OutputStream os = proc.getOutputStream()) {
                    os.write(input);
                    os.flush();
                }
            } else {
                proc.getOutputStream().close();
            }
            // stderr 必须并发排空：whisper.cpp/ggml 的日志可超过 64KB 管道缓冲，
            // 先读 stdout 到 EOF 会和子进程互卡。
            byte[][] errBox = new byte[1][];
            Thread drainer = new Thread(() -> {
                try {
                    errBox[0] = proc.getErrorStream().readAllBytes();
                } catch (Exception ignore) {
                    errBox[0] = new byte[0];
                }
            }, "harness-audio-stderr");
            drainer.setDaemon(true);
            drainer.start();
            byte[] out = proc.getInputStream().readAllBytes();
            if (!proc.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                proc.destroyForcibly();
                return null;
            }
            drainer.join(2000);
            return proc.exitValue() == 0 ? out : null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception ignore) {
            return null;
        } finally {
            if (proc.isAlive()) proc.destroyForcibly();
        }
    }

    /**
     * 落临时文件（whisper.cpp 只收路径，不收管道）。
     */
    public static Path tempWav(byte[] wav) {
        try {
            Path f = Files.createTempFile("harness-asr-", ".wav");
            Files.write(f, wav);
            f.toFile().deleteOnExit();
            return f;
        } catch (IOException e) {
            throw new AsrEngine.AsrException("临时音频写入失败: " + e.getMessage());
        }
    }
}
