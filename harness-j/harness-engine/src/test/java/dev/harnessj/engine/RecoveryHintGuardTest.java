package dev.harnessj.engine;

import dev.harnessj.common.prompts.RecoveryPrompts;
import dev.harnessj.context.Recovery;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 救援提示的映射守护。
 *
 * <p>{@code Recovery.hintFor} 按<b>错误码字面量</b>匹配。这类匹配有个隐蔽失效模式：
 * 工具层把 {@code ERR_FILE_NOT_FOUND} 改个名，Recovery 这边<b>不报错、不编译失败</b>，
 * 只是对应提示从此不再出现——排障能力静默退化为零，而且没人会察觉。
 * 本测试用两道闸堵住它：
 * <ol>
 *   <li>{@code codesStillEmittedByToolLayer()}：Recovery 依赖的每个错误码，必须仍能在
 *       已编译的工具层字节码里找到（改名即失败）；</li>
 *   <li>{@code everyCodeMapsToItsHint()}：表驱动断言"码 → 提示"对应关系（写错/漏分支即失败）。</li>
 * </ol>
 */
class RecoveryHintGuardTest {

    /** Recovery 依赖的错误码 → 期望命中的提示文案（与 hintFor 的分支一一对应）。 */
    private static final Map<String, String> CODE_TO_HINT = new LinkedHashMap<>();
    static {
        CODE_TO_HINT.put("ERR_EDIT_NOT_FOUND", RecoveryPrompts.EDIT_NOT_FOUND);
        CODE_TO_HINT.put("ERR_EDIT_MULTI_MATCH", RecoveryPrompts.EDIT_MULTI_MATCH);
        CODE_TO_HINT.put("ERR_STALE_CONTENT", RecoveryPrompts.STALE_CONTENT);
        CODE_TO_HINT.put("ERR_EDIT_BUSY", RecoveryPrompts.EDIT_BUSY);
        CODE_TO_HINT.put("ERR_FILE_NOT_FOUND", RecoveryPrompts.FILE_NOT_FOUND);
        CODE_TO_HINT.put("ERR_BASH_EXIT", RecoveryPrompts.BASH_EXIT);
        CODE_TO_HINT.put("ERR_NET_EMPTY", RecoveryPrompts.NET_UNREACHABLE);
        CODE_TO_HINT.put("ERR_WEB_UNREACHABLE", RecoveryPrompts.NET_UNREACHABLE);
        CODE_TO_HINT.put("ERR_WEB_HTTP", RecoveryPrompts.WEB_HTTP);
        CODE_TO_HINT.put("ERR_WEB_SCHEME", RecoveryPrompts.WEB_SCHEME_DENIED);
        CODE_TO_HINT.put("ERR_WEB_DENIED", RecoveryPrompts.WEB_SCHEME_DENIED);
        CODE_TO_HINT.put("ERR_CMD_NOT_FOUND", RecoveryPrompts.CMD_NOT_FOUND);
    }

    /** 无错误码、只能靠 stderr 文案兜底的分支（见 Recovery 类注释：根治要把分类前移到工具层）。 */
    private static final Map<String, String> TEXT_FALLBACK = Map.of(
            "no such file or directory", RecoveryPrompts.NO_SUCH_FILE,
            "permission denied", RecoveryPrompts.PERMISSION_DENIED,
            "syntax error", RecoveryPrompts.SYNTAX_ERROR,
            "DeadlineExceeded", RecoveryPrompts.TIMEOUT);

    @TestFactory
    Collection<DynamicTest> everyCodeMapsToItsHint() {
        List<DynamicTest> ts = new ArrayList<>();
        CODE_TO_HINT.forEach((code, hint) -> ts.add(DynamicTest.dynamicTest(code, () -> {
            Recovery.Enhanced e = Recovery.split("bash", "执行报错 (" + code + "): 原始 stderr 内容");
            assertTrue(e.injected(), code + " 应命中救援提示——多半是码改名了，或 hintFor 分支被删");
            assertEquals(RecoveryPrompts.LABEL + hint, e.hint(), code + " 映射到的提示与预期不符");
        })));
        // 兜底文案同样要有效：删掉它们不会让代码变干净，只会让提示消失
        TEXT_FALLBACK.forEach((frag, hint) -> ts.add(DynamicTest.dynamicTest("文案兜底:" + frag, () -> {
            Recovery.Enhanced e = Recovery.split("bash", "ERROR: " + frag);
            assertTrue(e.injected(), "文案兜底失效：stderr 含 \"" + frag + "\" 时应给出 " + hint);
            assertEquals(RecoveryPrompts.LABEL + hint, e.hint());
        })));
        return ts;
    }

    /** 工具原文必须一字未改地留在 raw 里（分列的意义所在）。 */
    @Test
    void rawTextIsNeverRewritten() {
        String raw = "执行报错 (ERR_BASH_EXIT): exit=1\nline1\nline2";
        Recovery.Enhanced e = Recovery.split("bash", raw);
        assertEquals(raw, e.raw(), "raw 必须是原串");
        assertFalse(e.raw().contains("harness-j"), "引擎文案不得混进工具原文");
    }

    /** 非错误输出不得凭空造出提示。 */
    @Test
    void nonError_neverInjects() {
        assertFalse(Recovery.split("bash", "BUILD SUCCESS").injected());
        assertFalse(Recovery.split("read_file", "1: hello").injected());
        assertNull(Recovery.split("bash", null).raw());
    }

    /** hint 自带标签：origin 是给我们审计用的元数据，模型只能从文本判断谁在说话。 */
    @Test
    void hintCarriesNamespaceLabel() {
        Recovery.Enhanced e = Recovery.split("bash", "执行报错 (ERR_FILE_NOT_FOUND): no such file");
        assertTrue(e.hint().startsWith("[harness-j "), "hint 必须自带命名空间标签：" + e.hint());
        assertFalse(e.hint().contains("系统"), "标签不得含『系统/system』字样——它会撞模型对 system prompt 的先验");
    }

    /**
     * 闸一：Recovery 依赖的错误码必须仍由工具层产出（扫已编译字节码里的字符串常量）。
     *
     * <p>扫 .class 而不是扫 .java：字节码是"真的会被执行的那份"，源文件里注释掉/删掉的码
     * 不该被算作存在。
     */
    @Test
    void codesStillEmittedByToolLayer() throws Exception {
        Set<String> emitted = scanCodesInCompiledClasses();
        assumeNotEmpty(emitted);
        List<String> missing = new ArrayList<>();
        for (String code : CODE_TO_HINT.keySet()) {
            if (!emitted.contains(code)) missing.add(code);
        }
        assertTrue(missing.isEmpty(),
                "这些错误码已不在工具层出现，但 Recovery 仍在匹配它们（提示已静默失效）：" + missing
                        + "\n若确系改名：同步改 Recovery.hintFor 与本表；若是刻意删除：把对应分支一并删掉，别留死匹配。");
    }

    private static void assumeNotEmpty(Set<String> s) {
        assertFalse(s.isEmpty(), "扫不到任何 ERR_ 码说明 classpath 定位失败，本测试当前无效——先修扫描");
    }

    /**
     * 扫工具层已编译产物里的字符串常量，收集其实际发出的 ERR_ 码。
     *
     * <p>扫字节码而不是源文件：字节码才是"真会被执行的那份"，源码里注释掉的码不该算存在。
     * <p>两种形态都要处理：{@code mvn test} 走 target/classes 目录；本模块若跑在已 install 的
     * reactor 之外，code source 会是 .m2 里的 jar——只判目录会让扫描静默返回空集，
     * 于是这道闸形同虚设（宁可显式失败，也不要"扫不到就跳过"）。
     */
    private static Set<String> scanCodesInCompiledClasses() throws Exception {
        Class<?> probe = Class.forName("dev.harnessj.tool.builtin.BashTool");
        Path root = Paths.get(probe.getProtectionDomain().getCodeSource().getLocation().toURI());
        Set<String> found = new HashSet<>();
        if (Files.isDirectory(root)) {
            try (Stream<Path> ws = Files.walk(root)) {
                List<Path> classes = ws.filter(f -> f.toString().endsWith(".class")).toList();
                for (Path p : classes) collect(readAll(Files.newInputStream(p)), found);
            }
        } else if (root.toString().endsWith(".jar")) {
            try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(root.toFile())) {
                Enumeration<? extends java.util.zip.ZipEntry> es = zf.entries();
                while (es.hasMoreElements()) {
                    java.util.zip.ZipEntry e = es.nextElement();
                    if (e.isDirectory() || !e.getName().endsWith(".class")) continue;
                    try (InputStream in = zf.getInputStream(e)) {
                        ByteArrayOutputStream bo = new ByteArrayOutputStream();
                        in.transferTo(bo);
                        collect(bo.toByteArray(), found);
                    }
                }
            }
        }
        return found;
    }

    /** 常量池里的字面量以 UTF-8/拉丁可读形式紧邻存放，直接抠 ERR_[A-Z0-9_]+ 片段即可。 */
    private static void collect(byte[] b, Set<String> out) {
        String s = new String(b, java.nio.charset.StandardCharsets.ISO_8859_1);
        int i = 0;
        while ((i = s.indexOf("ERR_", i)) >= 0) {
            int j = i;
            while (j < s.length() && (isAsciiAlnum(s.charAt(j)) || s.charAt(j) == '_')) j++;
            if (j > i + 4) out.add(s.substring(i, j));
            i = Math.max(j, i + 1);
        }
    }

    private static boolean isAsciiAlnum(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
    }

    private static byte[] readAll(InputStream in) throws Exception {
        try (in; ByteArrayOutputStream bo = new ByteArrayOutputStream()) {
            in.transferTo(bo);
            return bo.toByteArray();
        }
    }
}
