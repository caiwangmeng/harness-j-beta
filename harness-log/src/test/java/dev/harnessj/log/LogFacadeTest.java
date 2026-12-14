package dev.harnessj.log;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LogFacadeTest {

    private final ByteArrayOutputStream buf = new ByteArrayOutputStream();

    @AfterEach
    void reset() {
        Logs.use(null);
        Logs.setLevelSpec(null);
        System.clearProperty("harness.log.level");
    }

    private Log capture(String name) {
        Logs.use(new SimpleProvider(new PrintStream(buf, true, StandardCharsets.UTF_8)));
        return Logs.get(name);
    }

    @Test
    void 占位与维度渲染() {
        Log log = capture("dev.harnessj.demo");
        log.info("compact reason={} before={}", "pre_check", 1520);
        String out = buf.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("compact reason=pre_check before=1520"), out);
        assertFalse(out.contains("{}"), out);
    }

    @Test
    void 槽位不足时保留原样且多余参数追加() {
        Log log = capture("dev.harnessj.demo");
        log.info("a={} b={}", 1, 2, 3);
        assertTrue(buf.toString(StandardCharsets.UTF_8).contains("a=1 b=2 3"));
    }

    @Test
    void 末位异常不当参数吞掉() {
        Log log = capture("dev.harnessj.demo");
        log.error("failed step={}", 7, new IllegalStateException("boom"));
        String out = buf.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("failed step=7"), out);
        assertTrue(out.contains("java.lang.IllegalStateException: boom"), out);
        assertFalse(out.contains("7 boom"), out);
    }

    @Test
    void 转义花括号() {
        Log log = capture("dev.harnessj.demo");
        log.info("json like \\{} stays", 1);
        assertTrue(buf.toString(StandardCharsets.UTF_8).contains("json like {} stays"),
                buf.toString(StandardCharsets.UTF_8));
    }

    @Test
    void 级别门控不会构造字符串() {
        Logs.setLevelSpec("error");
        Log log = capture("dev.harnessj.demo");
        log.info("never {}", "x");
        log.error("shown {}", "y");
        String out = buf.toString(StandardCharsets.UTF_8);
        assertFalse(out.contains("never"), out);
        assertTrue(out.contains("shown y"), out);
        log.warn("blocked too");
        assertFalse(buf.toString(StandardCharsets.UTF_8).contains("blocked too"));
    }

    @Test
    void 前缀最长匹配优先() {
        Logs.setLevelSpec("warn,dev.harnessj=info,dev.harnessj.context=debug");
        assertTrue(Logs.get("dev.harnessj.engine").isEnabled(Level.INFO));
        assertFalse(Logs.get("dev.harnessj.engine").isEnabled(Level.DEBUG));
        assertTrue(Logs.get("dev.harnessj.context.SummaryCompactor").isEnabled(Level.DEBUG));
        assertTrue(Logs.get("other.thing").isEnabled(Level.WARN));
        assertFalse(Logs.get("other.thing").isEnabled(Level.INFO));
    }

    @Test
    void 运行期调级对已有视图生效() {
        Log base = capture("dev.harnessj.demo");
        Log view = base.session("sess_1");
        assertFalse(view.isDebugEnabled());
        Logs.setLevelSpec("debug");
        assertTrue(view.isDebugEnabled());
        view.debug("now {}", "visible");
        assertTrue(buf.toString(StandardCharsets.UTF_8).contains("now visible session=sess_1"));
    }

    @Test
    void 机密维度自动脱敏() {
        Log log = capture("dev.harnessj.demo");
        log.with("apiKey", "sk-abcdef123456").with("model", "glm-4.6").info("llm call");
        String out = buf.toString(StandardCharsets.UTF_8);
        assertFalse(out.contains("sk-abcdef123456"), out);
        assertTrue(out.contains("apiKey=[redact]") && out.contains("model=glm-4.6"), out);
    }

    @Test
    void none实现静默() {
        Logs.get("x");  // 先触发一次解析，避免 provider 缓存干扰
        Log log = Logs.get("dev.harnessj.demo");
        Logs.use(new dev.harnessj.log.spi.LogProvider() {
            @Override
            public String id() {
                return "none";
            }

            @Override
            public int priority() {
                return -1;
            }

            @Override
            public boolean enabled(String logger, Level level) {
                return false;
            }

            @Override
            public void write(String l, Level lv, java.util.Map<String, Object> t, String m, Throwable e) {
                throw new AssertionError("不该被调用");
            }
        });
        Log off = Logs.get("dev.harnessj.demo");
        assertFalse(off.isInfoEnabled());
        log.info("stale logger 不抛异常");
    }

    @Test
    void 实现抛异常时门面吞掉() {
        Logs.use(new dev.harnessj.log.spi.LogProvider() {
            @Override
            public String id() {
                return "broken";
            }

            @Override
            public int priority() {
                return 1;
            }

            @Override
            public boolean enabled(String logger, Level level) {
                return true;
            }

            @Override
            public void write(String l, Level lv, java.util.Map<String, Object> t, String m, Throwable e) {
                throw new IllegalStateException("appender 挂了");
            }
        });
        Log log = Logs.get("dev.harnessj.demo");
        log.info("still running");   // 不得抛
        assertEquals("broken", Logs.providerId());
    }

    @Test
    void 级别解析宽松() {
        assertEquals(Level.DEBUG, Level.parse("debug"));
        assertEquals(Level.TRACE, Level.parse("TRACE"));
        assertEquals(Level.INFO, Level.parse("400"));
        assertNull(Level.parse("whatever"));
    }
}
