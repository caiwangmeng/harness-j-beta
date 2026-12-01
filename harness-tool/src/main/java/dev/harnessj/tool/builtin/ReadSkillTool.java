package dev.harnessj.tool.builtin;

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

    private static final String[] DIRS = {".harness/skills", ".claude/skills"};

    static List<Path> skillFiles(Path workDir) throws IOException {
        List<Path> out = new ArrayList<>();
        for (String d : DIRS) {
            Path dir = workDir.resolve(d);
            if (!Files.isDirectory(dir)) continue;
            try (Stream<Path> s = Files.walk(dir, 2)) {
                s.filter(p -> p.getFileName().toString().equals("SKILL.md")).forEach(out::add);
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
                names.add(n.isEmpty() ? sk.getParent().getFileName().toString() : n);
            }
        } catch (IOException ignore) {
        }
        return names;
    }

    private static String frontmatter(String content, String key) {
        int a = content.indexOf("---");
        if (a < 0) return "";
        int b = content.indexOf("---", a + 3);
        if (b < 0) return "";
        for (String line : content.substring(a + 3, b).split("\n")) {
            String l = line.strip();
            if (l.startsWith(key)) return l.substring(key.length()).strip().replaceAll("^\"|\"$", "");
        }
        return "";
    }

    @Override
    public String name() {
        return "read_skill";
    }

    @Override
    public boolean readOnly() {
        return true;
    }

    @Override
    public ToolDefinition definition() {
        return new ToolDefinition("read_skill", "加载指定技能的完整操作指南（SKILL.md 正文）。先查 system 中的技能清单再按需调用。",
                "{\"type\":\"object\",\"properties\":{\"name\":{\"type\":\"string\"}},\"required\":[\"name\"]}");
    }

    @Override
    public ToolOutput execute(Context ctx) throws Exception {
        String name = ctx.str("name", null);
        if (name == null) return ToolOutput.error("list 模式:\n" + String.join("\n", scanNames(ctx.workDir())));
        for (Path sk : skillFiles(ctx.workDir())) {
            String content = Files.readString(sk, StandardCharsets.UTF_8);
            String n = frontmatter(content, "name:");
            if ((n.isEmpty() ? sk.getParent().getFileName().toString() : n).equals(name)) {
                int body = content.indexOf("---", content.indexOf("---") + 3);
                String text = body > 0 ? content.substring(body + 3).strip() : content;
                return ToolOutput.ok(name, "<skill_content name=\"" + name + "\">\n" + text + "\n</skill_content>");
            }
        }
        return ToolOutput.error("技能不存在: " + name + "。可用: " + String.join(", ", scanNames(ctx.workDir())));
    }
}
