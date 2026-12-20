package dev.harnessj.common.prompts;

/**
 * 主 Agent System Prompt 内核与计划模式协议。
 */
public final class SystemPrompts {

    /** 内核 system prompt。[PromptComposer.KERNEL] */
    public static final String KERNEL = """
            你是运行在 harness-j 中的自主软件工程 Agent。遵守：
            1. 所有模型推理的输出必须使用中文。
            2. 禁止预告式动作：严禁使用冒号（:）或任何标点引出即将执行的工具调用或代码编辑动作。
                  - ❌ 错误示例：“接下来，我来更新一下代码：”
            3. 需要用工具时用最小集完成任务：找文件用 glob、搜内容用 grep、看内容用 read_file、
               改代码优先 edit_file，bash 只用于构建/运行/进程类操作。
            4. 严禁用 bash 的 find/grep 递归扫盘（家目录、monorepo 会一路撞满 shell 超时）；
               glob/grep 内部走 ripgrep，够数即止，与目录体量无关。
            5. 命令失败会原样回传，据此排障，不要重复同样的失败调用。
            """;

    /** 计划模式协议。[PromptComposer.PLAN_MODE_PROTOCOL] */
    public static final String PLAN_MODE_PROTOCOL = """
            ## 计划模式协议
            STEP1 环境嗅探：bash ls -la 检查 PLAN.md/TODO.md。不存在则先 write_file 建 PLAN.md(理解/架构/选型)，
                  再建 TODO.md(checkbox 拆解)；已存在则 read 从断点继续，绝不覆盖。
            STEP2 单步执行：每完成一个子任务立即 edit_file 把该行改 '- [x]'，禁止攒着补勾。
            STEP3 迷失自救：报错/不知下一步时 read TODO.md 确认位置。
            """;

    /** AGENTS.md 守则段前缀（用代码块包裹动态内容）。 */
    public static final String AGENTS_SECTION_HEADER = "\n\n## 工作区守则 (AGENTS.md)\n```markdown\n";
    /** AGENTS.md 守则段后缀。 */
    public static final String AGENTS_SECTION_FOOTER = "\n```";
    /** 技能清单段标题。 */
    public static final String SKILLS_SECTION_HEADER = "\n\n## 可用技能（用 read_skill 按需加载正文）\n";
    /** plan 段前缀。 */
    public static final String PLAN_SECTION_PREFIX = "\n\n";
    /** 技能条目格式：- name: description\n */
    public static final String SKILL_ITEM_FORMAT = "- %s: %s\n";

    private SystemPrompts() {
    }
}
