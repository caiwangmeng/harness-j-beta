package dev.harnessj.eval;

import dev.harnessj.common.EvalDefaults;
import dev.harnessj.common.prompts.EvalPrompts;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * SWE-bench 式"基于测试的硬验收"：setup 建靶机 → agent 干活 → validate exit0 判定。[JC F-21][详细设计 §10]
 * Agent 吹得再天花乱坠，跑不过预写脚本就是 0 分。
 */
public final class BenchmarkRunner {

    public static List<TestResult> run(List<TestCase> cases, EngineFactory factory) {
        List<TestResult> out = new ArrayList<>();
        for (TestCase tc : cases) {
            long t0 = System.currentTimeMillis();
            String error = null;
            boolean passed = false;
            double cost = 0;
            try {
                Path sandbox = Files.createTempDirectory("bench-" + tc.id().replaceAll("[^a-z0-9]", "-"));
                if (tc.setupScript() != null && !tc.setupScript().isBlank()
                        && sh(sandbox, tc.setupScript()) != 0) {
                    throw new IllegalStateException("setup 失败=用例无效");
                }
                Runner engine = factory.build(sandbox, tc.maxTurns());
                cost = engine.run("bench-" + tc.id() + "-" + System.currentTimeMillis(), tc.taskPrompt());
                passed = sh(sandbox, tc.validateScript()) == 0;
            } catch (Exception e) {
                error = String.valueOf(e);
            }
            out.add(new TestResult(tc.id(), tc.name(), passed, cost, System.currentTimeMillis() - t0, error));
        }
        return out;
    }

    private static int sh(Path dir, String script) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("bash", "-c", script).directory(dir.toFile())
                .redirectErrorStream(true);
        Process p = pb.start();
        p.getInputStream().readAllBytes();
        return p.waitFor(EvalDefaults.DEF_SCRIPT_TIMEOUT_SEC, TimeUnit.SECONDS) ? p.exitValue() : -1;
    }

    public static String report(List<TestResult> rs) {
        int ok = (int) rs.stream().filter(TestResult::passed).count();
        StringBuilder sb = new StringBuilder("Benchmark: " + ok + "/" + rs.size() + " 通过\n");
        for (TestResult r : rs) {
            sb.append(String.format("  %s %-" + EvalDefaults.DEF_REPORT_NAME_WIDTH + "s cost=%.4f %6dms%s%n", r.passed() ? "PASS" : "FAIL",
                    r.name(), r.cost(), r.ms(), r.error() == null ? "" : " [" + r.error() + "]"));
        }
        return sb.toString();
    }

    /**
     * 内置离线冒烟用例：脚本化 agent 完成写文件，validate 用 grep 硬验收。
     */
    public static List<TestCase> builtinCases() {
        return List.of(
                new TestCase("test_001_edit", "edit 模糊替换版本",
                        "printf 'line1\\n  v = \\\"1.0.0\\\"\\nline3\\n' > config.txt",
                        EvalPrompts.TASK_EDIT_VERSION,
                        "grep -q '\\\\\"2.0.0\\\\\"' config.txt || grep -q 'v = \"2.0.0\"' config.txt", EvalDefaults.DEF_CASE_MAX_TURNS),
                new TestCase("test_002_write", "读码写说明",
                        "echo 'func main(){}' > m.go",
                        EvalPrompts.TASK_WRITE_NOTES,
                        "test -f NOTES.md && grep -q TODO NOTES.md", EvalDefaults.DEF_CASE_MAX_TURNS));
    }

    /**
     * 引擎工厂：由装配层提供（真 provider 或脚本 mock）。
     */
    public interface EngineFactory {
        Runner build(Path sandbox, int maxTurns);
    }

    public interface Runner {
        double run(String sessionId, String prompt) throws Exception;
    }

    public record TestCase(String id, String name, String setupScript, String taskPrompt,
                           String validateScript, int maxTurns) {
    }

    public record TestResult(String id, String name, boolean passed, double cost, long ms, String error) {
    }
}
