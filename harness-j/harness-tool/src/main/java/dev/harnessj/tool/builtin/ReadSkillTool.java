package dev.harnessj.tool.builtin;

import dev.harnessj.common.ContextDefaults;
import dev.harnessj.common.RepoPaths;
import dev.harnessj.common.ToolDefaults;
import dev.harnessj.common.ToolNames;
import dev.harnessj.common.prompts.ToolPrompts;
import dev.harnessj.schema.ToolDefinition;
import dev.harnessj.tool.BaseTool;
import dev.harnessj.tool.ToolOutput;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * read_skill：两段式技能披露的懒加载半环。System 只有元数据，正文按需进上下文；prune 对本工具输出豁免。[OC tool/skill.ts][JC F-10 演进落地]
 */
public final class ReadSkillTool implements BaseTool {

    private static final String[] DIRS = ToolDefaults.DEF_SKILL_DIRS;

    static List<Path> skillFiles(Path workDir) throws IOException {
        List<Path> out = new ArrayList<>();
        List<Path> roots = new ArrayList<>();
        for (String d : DIRS) {
            roots.add(workDir.resolve(d));
        }
        roots.add(Path.of(RepoPaths.home(), ContextDefaults.DEF_GLOBAL_SKILLS_DIR));
        for (Path dir : roots) {
            if (!Files.isDirectory(dir)) continue;
            try (Stream<Path> s = Files.walk(dir, ToolDefaults.DEF_SKILL_WALK_DEPTH)) {
                s.filter(p -> p.getFileName().toString().equals(ContextDefaults.DEF_SKILL_FILE)).forEach(out::add);
            }
        }
        return out;
    }

    static List<String> scanNames(Path workDir) {
        List<String> names = new ArrayList<>();
        try {
            for (Path sk : skillFiles(workDir)) {
                String c = Files.readString(sk, StandardCharsets.UTF_8);
                String n = frontmatter(c, "name:");
                String name = n.isEmpty() ? sk.getParent().getFileName().toString() : n;
                if (!names.contains(name)) names.add(name);
            }
        } catch (IOException ignore) {
        }
        return names;
    }

    private static String frontmatter(String content, String key) {
        int a = content.indexOf(ToolDefaults.DEF_FRONTMATTER_DELIM);
        if (a < 0) return "";
        int b = content.indexOf(ToolDefaults.DEF_FRONTMATTER_DELIM, a + ToolDefaults.DEF_FRONTMATTER_DELIM.length());
        if (b < 0) return "";
        for (String line : content.substring(a + 3, b).split("\n")) {
            String l = line.strip();
            if (l.startsWith(key)) return l.substring(key.length()).strip().replaceAll("^\"|\"$", "");
        }
        return "";
    }

    @Override
    public String name() {
        return ToolNames.READ_SKILL;
    }

    @Override
    public boolean readOnly() {
        return true;
    }

    @Override
    public ToolDefinition definition() {
        return new ToolDefinition(name(), ToolPrompts.SKILL_DESCRIPTION, ToolPrompts.SKILL_SCHEMA);
    }

    @Override
    public ToolOutput execute(Context ctx) throws Exception {
        String name = ctx.str("name", null);
        if (name == null) return ToolOutput.error(ToolPrompts.SKILL_LIST_MODE_PREFIX + String.join("\n", scanNames(ctx.workDir())));
        for (Path sk : skillFiles(ctx.workDir())) {
            String content = Files.readString(sk, StandardCharsets.UTF_8);
            String n = frontmatter(content, "name:");
            if ((n.isEmpty() ? sk.getParent().getFileName().toString() : n).equals(name)) {
                int body = content.indexOf(ToolDefaults.DEF_FRONTMATTER_DELIM, content.indexOf(ToolDefaults.DEF_FRONTMATTER_DELIM) + 3);
                String text = body > 0 ? content.substring(body + 3).strip() : content;
                Path dir = sk.getParent();
                return ToolOutput.ok(name, String.format(ToolPrompts.SKILL_CONTENT_WRAP, name, dir, text)
                        + String.format(ToolPrompts.SKILL_DIR_FOOTER, dir));
            }
        }
        return ToolOutput.error(String.format(ToolPrompts.SKILL_NOT_FOUND, name, String.join(", ", scanNames(ctx.workDir()))));
    }
}
