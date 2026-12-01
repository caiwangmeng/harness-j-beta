package dev.harnessj.context;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * 三层动态组装 System Prompt：极简内核(&lt;1K) + AGENTS.md + Skills 元数据。[JC F-10][详细设计 §4.1]
 *
 * <p>Skills 采用两段式披露：System 只放 name/description，正文由 read_skill 工具懒加载，
 * 已加载技能在 prune 中受保护。[OC skill/index.ts:47-60] 解析失败一律静默降级，组装永不报错阻塞主流程。[JC]
 */
public final class PromptComposer {

    private static final String KERNEL = """
            你是运行在 harness-j 中的自主软件工程 Agent。遵守：
            1. 所有模型推理的输出必须使用中文。
            2. 需要使用工具时，用最小工具集完成任务(read_file/write_file/edit_file/bash)，优先 edit_file 做局部修改。
            3. 命令失败会原样回传，据此排障，不要重复同样的失败调用。
            """;
    private static final String PLAN_MODE_PROTOCOL = """
            ## 计划模式协议
            STEP1 环境嗅探：bash ls -la 检查 PLAN.md/TODO.md。不存在则先 write_file 建 PLAN.md(理解/架构/选型)，
                  再建 TODO.md(checkbox 拆解)；已存在则 read 从断点继续，绝不覆盖。
            STEP2 单步执行：每完成一个子任务立即 edit_file 把该行改 '- [x]'，禁止攒着补勾。
            STEP3 迷失自救：报错/不知下一步时 read TODO.md 确认位置。
            """;

    private static String readAll(Path p) {
        try {
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    /**
     * 分段的静态前缀：[内核] [AGENTS.md 守则] [动态尾(plan+skills)]。段间分隔符随段首保留，
     * 故 {@code String.join("", segments())} 与旧的 compose() 逐字节一致。
     * 分段是为了让 Provider 能在每段末尾打 Anthropic cache_control 断点（内核/守则几乎不变，
     * 尾段变动只需重写差量）。[详细设计 §4.1]
     */
    public List<String> segments(Path workDir, boolean planMode) {
        List<String> out = new ArrayList<>();
        out.add(KERNEL);
        String instructions = InstructionFinder.find(workDir);
        if (!instructions.isBlank()) {
            out.add("\n\n## 工作区守则 (AGENTS.md)\n```markdown\n" + instructions + "\n```");
        }
        StringBuilder tail = new StringBuilder();
        if (planMode) {
            tail.append("\n\n").append(PLAN_MODE_PROTOCOL);
        }
        List<SkillLoader.Skill> skills = SkillLoader.discover(workDir);
        if (!skills.isEmpty()) {
            tail.append("\n\n## 可用技能（用 read_skill 按需加载正文）\n");
            for (SkillLoader.Skill s : skills) {
                tail.append("- ").append(s.name()).append(": ").append(s.description()).append('\n');
            }
        }
        if (tail.length() > 0) out.add(tail.toString());
        return out;
    }

    public String compose(Path workDir, boolean planMode) {
        return String.join("", segments(workDir, planMode));
    }

    /**
     * AGENTS.md 发现：全局（机器级事实）+ 项目级（工作区守则）**叠加**。
     *
     * <p>原先全局命中即 return，会让项目级 AGENTS.md 被静默忽略——现在两者拼接：
     * 全局放平台事实（OS/缺失命令/网络可达性），项目放本仓库约定。[OC instruction.ts:60-133]
     */
    static final class InstructionFinder {

        private static final List<Path> GLOBALS = List.of(
                Path.of(System.getProperty("user.home"), ".config/harness/AGENTS.md"),
                Path.of(System.getProperty("user.home"), ".claude/CLAUDE.md"));

        static String find(Path workDir) {
            StringBuilder out = new StringBuilder();
            for (Path g : GLOBALS) {
                if (Files.isRegularFile(g)) {
                    String txt = readAll(g).strip();
                    if (!txt.isBlank()) out.append(txt).append('\n');
                }
            }
            String project = findProject(workDir).strip();
            if (!project.isBlank()) {
                if (out.length() > 0) out.append('\n');
                out.append(project);
            }
            return out.toString();
        }

        /**
         * 项目级 first-win：按文件名优先级 findUp（≤12 层），首个命中的文件名收集全部并停止。
         */
        static String findProject(Path workDir) {
            Path dir = workDir.toAbsolutePath();
            String[] names = {"AGENTS.md", "CLAUDE.md", "CONTEXT.md"};
            for (String name : names) {
                Path cur = dir;
                StringBuilder acc = new StringBuilder();
                boolean hit = false;
                for (int up = 0; up < 12 && cur != null; up++) {
                    Path f = cur.resolve(name);
                    if (Files.isRegularFile(f)) {
                        acc.append(readAll(f));
                        hit = true;
                    }
                    cur = cur.getParent();
                }
                if (hit) return acc.toString();
            }
            return "";
        }
    }

    /**
     * 扫描 .harness/skills 或 .claw/skills 下各子目录的 SKILL.md，YAML Frontmatter 零依赖手写解析。[JC F-10]
     */
    static final class SkillLoader {
        static List<Skill> discover(Path workDir) {
            List<Skill> out = new ArrayList<>();
            for (String base : List.of(".harness/skills", ".claw/skills")) {
                Path dir = workDir.resolve(base);
                if (!Files.isDirectory(dir)) continue;
                try (Stream<Path> s = Files.list(dir)) {
                    s.filter(Files::isDirectory).forEach(sub -> {
                        Path sk = sub.resolve("SKILL.md");
                        if (Files.isRegularFile(sk)) {
                            String[] md = parseFrontmatter(readAll(sk));
                            out.add(new Skill(md[0].isEmpty() ? sub.getFileName().toString() : md[0], md[1], sk));
                        }
                    });
                } catch (IOException ignored) {
                }
            }
            return out;
        }

        /**
         * 返回 [name, description]。
         */
        static String[] parseFrontmatter(String content) {
            String name = "", desc = "";
            int start = content.indexOf("---");
            if (start < 0) return new String[]{"", ""};
            int end = content.indexOf("---", start + 3);
            if (end < 0) return new String[]{"", ""};
            for (String line : content.substring(start + 3, end).split("\n")) {
                String l = line.strip();
                if (l.startsWith("name:")) name = unquote(l.substring(5));
                else if (l.startsWith("description:")) desc = unquote(l.substring(12));
            }
            return new String[]{name, desc};
        }

        private static String unquote(String v) {
            v = v.strip();
            if (v.length() >= 2 && (v.startsWith("\"") && v.endsWith("\""))) return v.substring(1, v.length() - 1);
            return v;
        }

        record Skill(String name, String description, Path path) {
        }
    }
}
