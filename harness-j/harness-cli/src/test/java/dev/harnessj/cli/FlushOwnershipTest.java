package dev.harnessj.cli;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 跨层约定的构建期门禁：核心与探针之间那个<b>字符串</b>约定必须一致。
 *
 * <p><b>为什么需要这条测试</b>（CR-11.2 的代价）：日志后端的关闭权靠系统属性
 * {@code harness.log.owner=core} 交接 —— 探针在自己的 shutdown hook 里读它，看到就
 * 不再调 {@code Logs.shutdown()}。之所以用属性而不是方法调用，是因为
 * "核心不得 import d-impl / 探针 jar 不得 compile 核心模块"，两者之间<b>没有编译期通道</b>。
 * 好处是彻底解耦，代价是：改了一侧的字面量，另一侧<b>静默失效</b>——
 * 现象不是报错，而是"停服后结构化日志里查不到任何收尾记录"（探针又把日志提前关了），
 * 恰是最难归因的那类丢数据。所以把约定钉在构建期。
 *
 * <p>口径：两侧都用<b>字面量</b>写（探针侧读契约常量，契约里是字面量），本测试解析源码文本比对，
 * 不引入编译依赖 —— 引依赖就等于亲手破坏 CR-11.2。
 */
class FlushOwnershipTest {

    /** 契约层的键名常量（探针与未来的其它可摘除实现共用）。 */
    private static final Pattern CONTRACT_KEY =
            Pattern.compile("String\\s+PROP_LOG_OWNER\\s*=\\s*\"([^\"]+)\"");
    private static final Pattern CONTRACT_VALUE =
            Pattern.compile("String\\s+LOG_OWNER_CORE\\s*=\\s*\"([^\"]+)\"");
    /** 装配处真的写下去那两个值。 */
    private static final Pattern ASSEMBLY_SET =
            Pattern.compile("System\\.setProperty\\(\\s*\"([^\"]+)\"\\s*,\\s*\"([^\"]+)\"\\s*\\)");

    @Test
    void 契约必须声明日志归属键且装配处写的值一致() throws IOException {
        String contract = read(repoRoot().resolve(
                "d-interface/harness-probe/src/main/java/dev/harnessj/probe/ProbeDefaults.java"));
        String assemble = read(repoRoot().resolve(
                "harness-cli/src/main/java/dev/harnessj/cli/Assemble.java"));

        String key = group(CONTRACT_KEY, contract, 1);
        String value = group(CONTRACT_VALUE, contract, 1);
        assertNotNull(key, "契约层丢了 PROP_LOG_OWNER —— 探针与核心的收尾约定失去唯一真源");
        assertEquals("core", value, "LOG_OWNER_CORE 的取值被改了，需同步探针侧判断，实际=" + value);

        // 装配处可能有多个 setProperty（未来别的开关），只认 key 命中的那一条
        Matcher m = ASSEMBLY_SET.matcher(assemble);
        boolean found = false;
        while (m.find()) {
            if (!m.group(1).equals(key)) continue;
            found = true;
            assertEquals(value, m.group(2),
                    "Assemble 写下去的取值与契约 LOG_OWNER_CORE 不一致（探针会判为未交权，继续抢关日志）");
        }
        assertTrue(found, "Assemble 里没有 System.setProperty(\"" + key + "\", ...) —— "
                + "交权没生效，停服时 flush 的留痕会被探针的 hook 提前关掉的日志吞掉");
    }

    @Test
    void 探针侧必须真的按这个键让路() throws IOException {
        Path exitFile = repoRoot().resolve(
                "d-impl/harness-probe-agent/src/main/java/dev/harnessj/probe/agent/ExitReport.java");
        // 实现缺席时<b>跳过而不是失败</b>：CR-11.3 要求"删掉 d-impl 目录后 mvn install 全绿"，
        // 而这里断的是"实现存在时它有没有按约定让路"。探针整件被摘除后，核心自己设的
        // harness.log.owner 就是个无害的孤儿属性（没人读），不该把构建判红。
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isRegularFile(exitFile),
                "探针实现不存在（已被摘除），本项约定无对象可校验");
        // 光有核心侧设值不够：探针若不再读它，交权就是空转（日志照样被抢关）。
        String exit = read(exitFile);
        String key = group(CONTRACT_KEY, read(repoRoot().resolve(
                "d-interface/harness-probe/src/main/java/dev/harnessj/probe/ProbeDefaults.java")), 1);
        assertTrue(exit.contains("PROP_LOG_OWNER"),
                "ExitReport 不再读 " + key + " —— 交权约定在探针侧断链，收尾日志会被提前关闭");
        assertTrue(exit.contains("logsHandedOff()") && exit.contains("if (!logsHandedOff())"),
                "ExitReport 必须把 Logs.shutdown() 放在让路判断之后（无条件调就是抢关），实际片段见文件");
    }

    @Test
    void 核心必须把日志后端关闭做成兜底而不是只挂在收尾步骤里() throws IOException {
        // Logs.shutdown() 只写在 flush 步骤里有个洞：flush 中途抛异常 → 那一步跑不到 →
        // 而探针已经让路不再关 → 没有任何人关 bufferedIO，尾部日志整段丢。
        // 所以它必须同时出现在 RunLog 的 shutdown hook（收尾序列之外）里。
        String runlog = read(repoRoot().resolve("harness-cli/src/main/java/dev/harnessj/cli/RunLog.java"));
        assertTrue(runlog.contains("dev.harnessj.log.Logs.shutdown()"),
                "RunLog 的 hook 里必须兜一次 Logs.shutdown()（flush 炸掉时仍要关 bufferedIO）");
        int hookAt = runlog.indexOf("private static void closeSafely");
        int shutAt = runlog.indexOf("dev.harnessj.log.Logs.shutdown()");
        assertTrue(hookAt > 0 && shutAt > hookAt,
                "Logs.shutdown() 必须落在 closeSafely() 内部，实际 hookAt=" + hookAt + " shutAt=" + shutAt);
    }

    // ---- helpers ----

    private static String group(Pattern p, String src, int idx) {
        Matcher m = p.matcher(src);
        return m.find() ? m.group(idx) : null;
    }

    private static String read(Path f) throws IOException {
        assertTrue(Files.isRegularFile(f), "文件不存在（目录动过而本测试没跟着改＝静默漏检）: " + f);
        return Files.readString(f);
    }

    /**
     * 仓库根判定与 {@code DependencyGateTest.repoRoot()} 同法：认 {@code harness-deps/pom.xml}
     * 这个只可能出现在根目录的标志文件，最多上溯 4 层。
     *
     * <p>刻意不复用它：两个测试类各自私有、互不引用（测试之间不该有依赖）。
     * 也<b>不能</b>回退成 ".."（我第一版那么写过）—— 目录挪动后静默指错根，
     * 本测试读不到文件却仍然"通过"，门禁形同虚设。宁可抛异常。
     */
    private static Path repoRoot() {
        Path p = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        for (int i = 0; i < 4 && p != null; i++, p = p.getParent()) {
            if (Files.isRegularFile(p.resolve("harness-deps/pom.xml"))) return p;
        }
        throw new IllegalStateException("找不到仓库根（harness-deps/pom.xml），当前 "
                + System.getProperty("user.dir"));
    }
}
