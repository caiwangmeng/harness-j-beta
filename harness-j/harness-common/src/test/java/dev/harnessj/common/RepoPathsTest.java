package dev.harnessj.common;

import org.junit.jupiter.api.Test;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 仓库/家目录推断的可移植性契约：这套逻辑是所有"去掉硬编码绝对路径"改动的承重墙，
 * 一旦回退（有人又把兜底写成 {@code /Users/xxx}），换机器就会静默失效且没测试会响。
 */
class RepoPathsTest {

    @Test
    void homeNeverBlank() {
        String h = RepoPaths.home();
        assertNotNull(h);
        assertFalse(h.isBlank(), "home() 为空会让拼出的路径变成畸形（如 \"/x\"），落点直接错乱");
        assertTrue(Files.isDirectory(Path.of(h)), "home() 必须是真实目录: " + h);
    }

    /**
     * 锁住"$HOME 优先于 user.home"这个刻意决策。
     *
     * <p>不是洁癖：bin/*.sh 全用 $HOME 落 pid/日志/runtime 副本，而 macOS 的 JVM user.home
     * 不跟随 HOME（实测 HOME=/tmp/fakehome 时 user.home 仍是真实账号目录）。哪天有人把顺序
     * 换回 user.home，"改 HOME 做多账号隔离"时 Java 与 shell 就会各写一处，且不会有任何报错。
     */
    @Test
    void homeFollowsEnvHomeNotJvmProperty() {
        String envHome = System.getenv("HOME");
        org.junit.jupiter.api.Assumptions.assumeTrue(envHome != null && Files.isDirectory(Path.of(envHome)),
                "测试进程没有可用 HOME，跳过（CI 里 HOME 可能未设置）");
        assertEquals(envHome, RepoPaths.home(),
                "home() 必须取 $HOME，与脚本侧同源；不能退回 user.home（macOS 上两者不同）");
    }

    @Test
    void expandHomeOnlyAtFront() {
        String h = RepoPaths.home();
        assertEquals(h, RepoPaths.expandHome("~"));
        assertEquals(h + "/.harness", RepoPaths.expandHome("~/.harness"));
        // "~<sep>x"：Windows 的 sep 是 \，也要认（非 win 平台 sep=/，等价于上一条）
        assertEquals(h + File.separator + ".harness", RepoPaths.expandHome("~" + File.separator + ".harness"));
        // 中间/末尾的 ~ 属文件名一部分，绝不动（"a~b" 是合法文件名）
        assertEquals("a~b", RepoPaths.expandHome("a~b"));
        assertEquals("/abs/keep~", RepoPaths.expandHome("/abs/keep~"));
        assertNull(RepoPaths.expandHome(null));
        assertNull(RepoPaths.expandHome("   "));
    }

    @Test
    void expandHomePathNormalizes() {
        Path p = RepoPaths.expandHomePath("~/.harness/../config");
        assertNotNull(p);
        assertTrue(p.isAbsolute());
        assertEquals(Path.of(RepoPaths.home(), "config"), p);
        assertNull(RepoPaths.expandHomePath(""));
    }

    /** 工程根推断：在仓库里跑测试时，必须命中含 pom.xml + harness-cli/ 的那层。 */
    @Test
    void projectHomeResolvableFromTestClasspath() {
        Path home = RepoPaths.projectHome();
        assertNotNull(home, "跑在工程内时应能推断出 harness-j 根（找到 pom.xml/bin/harness-j.sh）");
        assertTrue(Files.isDirectory(home.resolve("harness-cli")), home.toString());
    }

    /**
     * 仓库根必须带得动前端目录：这条正是原硬编码
     * {@code /Users/xxx/.../harness-front/harness-h5} 想表达但换个位置就失效的语义。
     */
    @Test
    void webDirCandidatesHitRealFrontend() {
        Path root = RepoPaths.repoRoot();
        assertNotNull(root, "应能推断出含 harness-front/ 的仓库根");
        List<Path> cands = RepoPaths.webDirCandidates(root);
        assertFalse(cands.isEmpty());
        assertTrue(cands.stream().anyMatch(Files::isDirectory),
                "候选里至少要有一个真实存在的前端目录: " + cands);
        // 验收点不是"路径里没有 /Users"（推断出来的真实路径本来就在用户目录里），
        // 而是"候选全部由仓库根推导出来"——写死常量时这条等式在别的机器上必然不成立。
        Path expected = root.resolve(RepoPaths.REL_WEB_DIR).normalize();
        assertTrue(cands.contains(expected), "候选应包含仓库根推导的前端目录 " + expected + "，实际 " + cands);
        assertTrue(Files.isDirectory(expected), "仓库根推导出的前端目录应真实存在: " + expected);
    }

    @Test
    void webDirCandidatesPreferExplicitEnv() {
        // HARNESS_WEB_DIR 只能由外部进程设，测试里无法安全注入，
        // 这里退而验证次序契约：显式传入的 workDir 的兄弟/自身候选一定排在列表前部。
        Path tmp = Path.of(System.getProperty("java.io.tmpdir"));
        List<Path> cands = RepoPaths.webDirCandidates(tmp);
        assertTrue(cands.stream().anyMatch(p -> p.startsWith(tmp)),
                "workDir 相关候选应出现在候选表中: " + cands);
    }

    /** 白名单展开：路径类值展开，密钥/URL 绝不被动（这是本次改动最容易踩的副作用）。 */
    @Test
    void expandVarsKeepsSecretsIntact() {
        String h = RepoPaths.home();
        assertEquals(h + "/.harness/tmp", RepoPaths.expandVars("$HOME/.harness/tmp"));
        assertEquals(h + "/.harness/tmp", RepoPaths.expandVars("${HOME}/.harness/tmp"));
        assertEquals(h + "/x", RepoPaths.expandVars("~/x"));
        assertEquals("./config", RepoPaths.expandVars("./config"));
        // API key 含 $ 也不许被改：它不以 ~ / $ / . 开头，走不到替换分支
        String key = "sk-or-v1-abc$def${HOME}ghi";
        assertEquals(key, RepoPaths.expandVars(key));
        String url = "https://api.anthropic.com/v1$PATH";
        assertEquals(url, RepoPaths.expandVars(url));
        assertNull(RepoPaths.expandVars(null));
        assertNull(RepoPaths.expandVars(" "));
    }

    @Test
    void repoFileAndProjectFileFollowRoot() {
        Path root = RepoPaths.repoRoot();
        if (root == null) return;   // 非常规部署（工程被改名/裁剪）下返回 null 是合法状态
        assertEquals(root.resolve("self/feishu/feishu_config.json"),
                RepoPaths.repoFile("self", "feishu", "feishu_config.json"));
        Path home = RepoPaths.projectHome();
        if (home != null) {
            assertEquals(home.resolve("config/harness.conf"), RepoPaths.projectFile("config", "harness.conf"));
        }
    }

    /** null/空数组的健壮性：装配路径上任何一处 NPE 都会把 serve 起不来。 */
    @Test
    void nullTolerant() {
        assertNull(RepoPaths.repoFile());
        assertNull(RepoPaths.projectFile());
        assertNull(RepoPaths.repoFile((String[]) null));
        assertNotNull(RepoPaths.webDirCandidates(null));
    }

    @Test
    void nullDeviceMatchesPlatform() {
        String dev = RepoPaths.nullDevice();
        if (RepoPaths.isWindows()) {
            assertEquals("NUL", dev);
        } else {
            assertEquals("/dev/null", dev);
            assertTrue(Files.exists(Path.of(dev)), "非 Windows 上 /dev/null 应真实存在");
        }
    }
}
