package dev.harnessj.log.log4j2;

import dev.harnessj.log.Level;
import dev.harnessj.log.Log;
import dev.harnessj.log.Logs;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 实现侧行为：装载、级别同步、文件落地、维度渲染。
 *
 * <p>每例都用独立的 {@link Log4j2Provider} 实例并显式 {@code Logs.use(...)}，
 * 不依赖 classpath 上的 services 顺序（门面自动解析路径由 harness-log 的测试覆盖）。
 */
class Log4j2ProviderTest {

    @TempDir
    Path tmp;

    @AfterEach
    void reset() {
        Logs.shutdown();
        Logs.use(null);
        Logs.setLevelSpec(null);
        System.clearProperty("harness.log.file");
        System.clearProperty("log4j2.configurationFile");
    }

    private Log bind() {
        Logs.use(new Log4j2Provider());
        return Logs.get("dev.harnessj.test");
    }

    @Test
    void 内置配置可用且维度进消息() {
        Log log = bind();
        assertTrue(Logs.providerId().equals("log4j2"));
        log.session("sess_9").info("prune done pruned={} protect={}", 12, 8000);
    }

    @Test
    void 滚动文件落地可查() throws Exception {
        Path f = tmp.resolve("h.log");
        System.setProperty("harness.log.file", f.toString());
        Log log = bind();
        log.warn("overflow watermark={} prompt={}", 160000, 152000);
        Logs.shutdown();
        String content = Files.readString(f);
        assertTrue(content.contains("overflow watermark=160000 prompt=152000"), content);
        assertTrue(content.contains("WARN"), content);
    }

    @Test
    void 运行期调级实现侧同步() {
        Log log = bind();
        Logs.setLevelSpec("error");
        assertFalse(log.isDebugEnabled());
        Logs.setLevelSpec("trace");
        assertTrue(log.isTraceEnabled(), "root 级别应随门面 minimum 一起放宽");
        assertTrue(Logs.describe().contains("log4j2"), Logs.describe());
        log.trace("trace reachable {}", 1);
    }

    @Test
    void 用户自带配置路径不报错() {
        // 只验证「不走内置装载」这条分支不会炸：log4j2 自己解析 file: URL。
        System.setProperty("log4j2.configurationFile", getClass().getResource("/self-log4j2.xml").toString());
        Log log = bind();
        log.info("user config path ok");
    }
}
