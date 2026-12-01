package dev.harnessj.context;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ReminderInjectorTest {

    @Test
    void bashFingerprintNormalizesByVerbAndHost() {
        // 真实会话：连换 4 个 URL 探同一个站点，参数每次不同 → 必须归一到同一指纹
        String a = ReminderInjector.fingerprint("bash", "{\"command\": \"curl -sL --max-time 15 https://docs.spring.io/spring-ai/reference/getting-started.html\"}");
        String b = ReminderInjector.fingerprint("bash", "{\"command\": \"curl -sL --max-time 20 https://docs.spring.io/other.html -o /tmp/x.html\"}");
        String c = ReminderInjector.fingerprint("bash", "{\"command\": \"curl -s https://raw.githubusercontent.com/a/b/main/README.md\"}");
        assertEquals(a, b, "同 host 的 curl 应归一为同一指纹");
        assertNotEquals(a, c, "不同 host 应区分开");
    }

    @Test
    void nonBashKeepsRawArgsAndConsecutiveFailuresTriggerReminder() {
        ReminderInjector ri = new ReminderInjector();
        String fp = ReminderInjector.fingerprint("read_file", "{\"path\":\"/a/b.java\"}");
        assertNull(ri.record(fp, true));
        assertNull(ri.record(fp, true));
        assertNotNull(ri.record(fp, true), "第 3 次同指纹失败应注入提醒");
        assertNull(ri.record(fp, false), "成功即复位");
        assertNull(ri.record(fp, true));
    }
}
