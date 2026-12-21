package dev.harnessj.context;

import dev.harnessj.common.ContextDefaults;
import dev.harnessj.common.RepoPaths;
import dev.harnessj.common.prompts.SystemPrompts;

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

    private static final dev.harnessj.log.Log log = dev.harnessj.log.Logs.get(PromptComposer.class);

    private static final String KERNEL = SystemPrompts.KERNEL;
    private static final String PLAN_MODE_PROTOCOL = SystemPrompts.PLAN_MODE_PROTOCOL;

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
            out.add(SystemPrompts.AGENTS_SECTION_HEADER + instructions + SystemPrompts.AGENTS_SECTION_FOOTER);
        }
        StringBuilder tail = new StringBuilder();
        if (planMode) {
            tail.append(SystemPrompts.PLAN_SECTION_PREFIX).append(PLAN_MODE_PROTOCOL);
        }
        List<SkillLoader.Skill> skills = SkillLoader.discover(workDir);
        if (!skills.isEmpty()) {
            tail.append(SystemPrompts.SKILLS_SECTION_HEADER);
            for (SkillLoader.Skill s : skills) {
                tail.append(String.format(SystemPrompts.SKILL_ITEM_FORMAT, s.name(), s.description()));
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

        private static final List<Path> GLOBALS = java.util.Arrays.stream(ContextDefaults.DEF_GLOBAL_INSTRUCTION_FILES)
                .map(rel -> Path.of(RepoPaths.home(), rel)).toList();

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
            String[] names = ContextDefaults.DEF_AGENTS_FILE_NAMES;
            for (String name : names) {
                Path cur = dir;
                StringBuilder acc = new StringBuilder();
                boolean hit = false;
                for (int up = 0; up < ContextDefaults.DEF_AGENTS_MAX_UPWARD && cur != null; up++) {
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
     * 会话级技能重载：扫描全局 ~/.harness/skills + 会话工作目录下的 .harness/skills / .claude/skills，
     * 打印加载日志。新建会话或切换工作目录后调用；系统提示词组装本身每轮也会实时发现。
     *
     * @return 本次为该会话加载的技能清单（全局在前，项目同名覆盖全局）
     */
    public static List<SkillLoader.Skill> reloadSkills(String sessionId, Path workDir) {
        List<SkillLoader.Skill> skills = SkillLoader.discover(workDir);
        long global = skills.stream().filter(s -> "global".equals(SkillLoader.scope(s.path()))).count();
        log.info("skills 会话 {} 工作目录 {} 命中 {} 个（全局 {} / 项目 {}）",
                sessionId, workDir, skills.size(), global, skills.size() - global);
        for (SkillLoader.Skill s : skills) {
            log.info("skills   - {} [{}] {}", s.name(), SkillLoader.scope(s.path()), s.path());
        }
        return skills;
    }

    /** 全局技能目录：~/.harness/skills。 */
    public static Path globalSkillsDir() {
        return Path.of(RepoPaths.home(), ContextDefaults.DEF_GLOBAL_SKILLS_DIR);
    }

    /**
     * 扫描全局 ~/.harness/skills 与工作目录下 .harness/skills / .claude/skills 各子目录的
     * SKILL.md，YAML Frontmatter 零依赖手写解析。[JC F-10]
     * 同名技能项目级覆盖全局级。
     */
    public static final class SkillLoader {

        /** 该技能路径属于全局目录还是项目目录。 */
        public static String scope(Path skillPath) {
            return skillPath.startsWith(globalSkillsDir()) ? "global" : "project";
        }

        public static List<Skill> discover(Path workDir) {
            java.util.LinkedHashMap<String, Skill> byName = new java.util.LinkedHashMap<>();
            scanDir(globalSkillsDir(), byName);
            for (String base : ContextDefaults.DEF_SYSTEM_SKILL_DIRS) {
                scanDir(workDir.resolve(base), byName);
            }
            return new ArrayList<>(byName.values());
        }

        private static void scanDir(Path dir, java.util.Map<String, Skill> acc) {
            if (!Files.isDirectory(dir)) return;
            try (Stream<Path> s = Files.list(dir)) {
                s.filter(Files::isDirectory).forEach(sub -> {
                    Path sk = sub.resolve(ContextDefaults.DEF_SKILL_FILE);
                    if (Files.isRegularFile(sk)) {
                        String[] md = parseFrontmatter(readAll(sk));
                        String name = md[0].isEmpty() ? sub.getFileName().toString() : md[0];
                        acc.put(name, new Skill(name, md[1], sk));
                    }
                });
            } catch (IOException ignored) {
            }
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

        public record Skill(String name, String description, Path path) {
        }
    }
}
