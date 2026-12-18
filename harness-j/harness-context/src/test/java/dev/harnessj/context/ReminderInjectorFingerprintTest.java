package dev.harnessj.context;

import org.junit.jupiter.api.Test;

import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 指纹归一的栈溢出回归（事故编号：自动中断根因定位-20261218）。
 *
 * <p>原 {@code CMD_FIELD} 正则 {@code "command"\s*:\s*"((?:[^"\\]|\\.)*)"} 属
 * 「量词内含分支」的回溯结构，每吃 1 字符压 ~6 层 Java 栈帧，实测 args ≥1650 字符即抛
 * {@link StackOverflowError}；该 Error 抛在 observation 回填循环里，把整轮 run 打成
 * {@code 原因=error:java.lang.StackOverflowError}（最近 19 次 run 中占 10 次）。
 * 这里把「不抛任何 Throwable」固化为断言，防止有人再把正则加回来。
 */
class ReminderInjectorFingerprintTest {

    /** 仅在 short 输入上用作等价 oracle（该正则自己会在长输入上炸，见本类注释）。 */
    private static final Pattern LEGACY = Pattern.compile("\"command\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");

    private static String heredoc(int bodyLines) {
        StringBuilder sb = new StringBuilder("{\"command\": \"cat > /tmp/x.js <<'EOF'\\n");
        for (int i = 0; i < bodyLines; i++) sb.append("var i=").append(i).append("; // 中文注释\\n");
        sb.append("EOF\\n\"}");
        return sb.toString();
    }

    @Test
    void longHeredocArgsNeverThrow() {
        // 事故现场的真实量级：一次写 CSS/JS 的 heredoc（几十 KB）
        for (int lines : new int[]{100, 3_000, 30_000, 300_000}) {
            String args = heredoc(lines);
            assertDoesNotThrow(() -> ReminderInjector.fingerprint("bash", args),
                    "args 长度 " + args.length() + " 不应抛出");
            assertDoesNotThrow(() -> ReminderInjector.strictFingerprint("bash", args));
        }
    }

    @Test
    void longArgsFingerprintIsStableAndDistinguishesVerb() {
        String big = heredoc(20_000);
        assertEquals(ReminderInjector.fingerprint("bash", big), ReminderInjector.fingerprint("bash", big));
        // 同长度不同动词必须区分（闸门只截前缀，不能把不同命令并成一个指纹）
        String other = big.replace("cat >", "sed -e");
        assertNotEquals(ReminderInjector.fingerprint("bash", big),
                ReminderInjector.fingerprint("bash", other));
    }

    @Test
    void scannerMatchesLegacyRegexOnShortInputs() {
        String[] cases = {
                "{\"command\": \"curl -s https://a.io/x\"}",
                "{\"command\":\"ls -la\\techo \\\"q\\\"\"}",
                "{\"timeout\": 5, \"command\": \"git log --oneline\"}",
                "{\"command\": \"echo \\\\n && pwd\"}",
                "{\"command\": \"\"}",
                "{\"path\": \"/tmp/a\", \"pattern\": \"x\"}",
                "{\"note\": \"the \\\"command\\\" field is absent\"}",
                "{\"command\": 123}",
                "{\"command\": \"awk '{print $1}' f\"}",
        };
        for (String s : cases) {
            String raw = ReminderInjector.normalizeArgs(s);
            var m = LEGACY.matcher(raw);
            String legacy = m.find() ? m.group(1) : null;
            assertEquals(legacy, ReminderInjector.scanCommandField(raw), "等价性破坏于: " + s);
        }
    }

    @Test
    void scannerToleratesTruncatedAndMalformedArgs() {
        // args 被上游截断（无闭合引号）→ 返回 null，由调用方回落到整串归一（与原正则
        // find()==false 的行为一致），且不抛
        assertNull(ReminderInjector.scanCommandField("{\"command\": \"tail -f no_close"));
        assertNull(ReminderInjector.scanCommandField("{\"other\": 1}"), "无 command 键应返回 null");
        assertNull(ReminderInjector.scanCommandField("{\"command\" 1}"), "键后非冒号应返回 null");
        assertNull(ReminderInjector.scanCommandField("{\"command\": 123}"), "值非字符串应返回 null");
    }

    @Test
    void cappedScanEqualsFullScanPrefix() {
        // 边扫边停（cap）与不设上限扫描，在超长输入上必须给出同一前缀 → 闸门不改变指纹语义
        String cmd = "cat >> a.css <<'EOF'\\n" + ".x{y:z}\\n".repeat(20_000) + "EOF\\n";
        String json = "{\"command\": \"" + cmd + "\"}";
        String capped = ReminderInjector.scanCommandField(json, 4096);
        assertNotNull(capped);
        assertEquals(4096, capped.length());
        assertEquals(ReminderInjector.scanCommandField(json).substring(0, 4096), capped);
        // 转义密集形态同样等价（转义对占 2 字符，停止点按产出字符计）
        String dense = "{\"command\": \"echo \\\"a\\\" " + "b\\t".repeat(20_000) + "\"}";
        assertEquals(ReminderInjector.scanCommandField(dense).substring(0, 4096),
                ReminderInjector.scanCommandField(dense, 4096));
    }

    @Test
    void missingCommandFallsBackToWholeArgs() {
        // 抓不到 command 就用整串归一（老行为）。首 token 相同则并指纹 —— 这是粗归一的
        // <b>既有</b>语义，可接受：它只影响「多注入一句提醒」；真正会拒调用的是
        // strictFingerprint（DoomTracker），后者看完整参数。
        String a = ReminderInjector.fingerprint("bash", "{\"script\": \"a.sh\"}");
        String b = ReminderInjector.fingerprint("bash", "{\"script\": \"b.sh\"}");
        assertEquals(a, b);
        assertNotEquals(ReminderInjector.strictFingerprint("bash", "{\"script\": \"a.sh\"}"),
                ReminderInjector.strictFingerprint("bash", "{\"script\": \"b.sh\"}"),
                "拦停判据必须区分不同参数");
        // 首 token 不同则必须分开（证明 4096 闸门没把不同命令并成一个）
        assertNotEquals(ReminderInjector.fingerprint("bash", "{\"aaa\": 1}"),
                ReminderInjector.fingerprint("bash", "{\"bbb\": 1}"));
    }
}
