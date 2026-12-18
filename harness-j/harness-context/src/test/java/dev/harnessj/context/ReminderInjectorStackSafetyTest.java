package dev.harnessj.context;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * F1 的<b>独立哨兵</b>：只调用公开 API（{@code fingerprint/strictFingerprint}），
 * 不引用任何包内方法。
 *
 * <p>为什么要和 {@code ReminderInjectorFingerprintTest} 分开：后者依赖内部方法
 * {@code scanCommandField}，把 {@code ReminderInjector} 回退成正则版本时它会<b>编译失败</b>而非
 * 跑成红灯——等于没有回归护栏。本类在旧实现下能编译、且必然以
 * {@link StackOverflowError} 失败，才真正守住「超大 bash 参数不得抛」。
 *
 * <p>另一个必须存在的理由：引擎侧的
 * {@code AgentEngineLongArgsRegressionTest} 在「旧正则 + F2 兜底」下是<b>全绿</b>的
 * （F2 会把 SOE 静默吞掉，只留一条 WARN）。所以「run 没被打断」并不能证明 F1 还在——
 * 指纹是否真的算出来了，只有这里能证明。
 *
 * <p>事故编号：自动中断根因定位-20261218。原 {@code CMD_FIELD} 正则属「量词内含交替」的
 * 回溯结构，栈深随输入线性增长，实测 args ≥1650 字符即抛，占最近 19 次 run 的 10 次暴死。
 */
class ReminderInjectorStackSafetyTest {

    private static String heredoc(int bodyLines) {
        StringBuilder sb = new StringBuilder("{\"command\": \"cat > /tmp/x.js <<'EOF'\\n");
        for (int i = 0; i < bodyLines; i++) sb.append("var i=").append(i).append("; // 可折叠过程块\\n");
        sb.append("EOF\\n\"}");
        return sb.toString();
    }

    @Test
    void fingerprintNeverThrowsOnLargeArgs() {
        for (int lines : new int[]{200, 3_000, 30_000, 300_000}) {
            String args = heredoc(lines);
            String fp = assertDoesNotThrow(() -> ReminderInjector.fingerprint("bash", args),
                    "fingerprint 在 args 长度 " + args.length() + " 时抛出——正则栈溢出回归");
            assertNotNull(fp);
            assertTrue(fp.startsWith("bash:"), "指纹格式应为 bash:<hex>，实际=" + fp);
            assertDoesNotThrow(() -> ReminderInjector.strictFingerprint("bash", args));
        }
    }

    /**
     * 关键断言：指纹必须<b>真的算出来</b>，而不是被上层 catch 掉后留下一个空转的值。
     * 事故形态下 heredoc 以 {@code cat} 开头，动词命中后指纹应稳定且可预期。
     */
    @Test
    void fingerprintIsActuallyComputedNotSilentlyDropped() {
        String big = heredoc(20_000);
        String fp = ReminderInjector.fingerprint("bash", big);
        // 小输入走同一归一路径（动词 cat、无 host）→ 大小输入的指纹必须一致，
        // 这条只有在「两边都真的算完」时才成立；一边抛出一边算出就会不等。
        String small = ReminderInjector.fingerprint("bash",
                "{\"command\": \"cat > /tmp/x.js <<'EOF'\\nvar i=0; // 可折叠过程块\\nEOF\\n\"}");
        assertEquals(small, fp, "大参数与小参数应归一到同一指纹（说明扫描真的完成了）");
    }

    @Test
    void largeArgsKeepVerbAndHostDiscrimination() {
        // 截断闸门不能让不同命令并成一个指纹（否则拦停/提醒都会失真）
        String tail = "\\n" + "padding line\\n".repeat(6_000);
        String curlA = ReminderInjector.fingerprint("bash", "{\"command\": \"curl -s https://a.io/x" + tail + "\"}");
        String curlB = ReminderInjector.fingerprint("bash", "{\"command\": \"curl -s https://b.io/y" + tail + "\"}");
        String gitCmd = ReminderInjector.fingerprint("bash", "{\"command\": \"git clone https://a.io/z" + tail + "\"}");
        assertNotEquals(curlA, curlB, "不同 host 必须区分");
        assertNotEquals(curlA, gitCmd, "不同动词必须区分");
    }
}
