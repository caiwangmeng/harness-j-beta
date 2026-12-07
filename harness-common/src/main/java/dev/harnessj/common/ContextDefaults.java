package dev.harnessj.common;

/**
 * 上下文层默认值：压缩水位线、prune 保护、token 估算口径等。
 */
public final class ContextDefaults {

    // ---- Compactor（发送前机械整形） ----
    /** 默认水位线（字符）。 */
    public static final int DEF_COMPACT_WATERMARK_CHARS = 48_000;
    /** 默认保护区消息条数。 */
    public static final int DEF_COMPACT_RETAIN_LAST_MSGS = 6;
    /** 远期工具输出超此长度即整段掩码（字符）。 */
    public static final int DEF_TOOL_RESULT_MASK_THRESHOLD = 200;
    /** 保护区单条工具输出超此即掐头去尾（字符）。 */
    public static final int DEF_PROTECT_TOOLCAP = 1000;
    /** 掩码时保留头部（字符）。 */
    public static final int DEF_MASK_HEAD = 500;
    /** 掩码时保留尾部（字符）。 */
    public static final int DEF_MASK_TAIL = 500;
    /** 远期推理折叠阈值（字符）。 */
    public static final int DEF_REASONING_FOLD_THRESHOLD = 120;

    // ---- SummaryCompactor / prune ----
    /** prune 保护最近 token。 */
    public static final int DEF_PRUNE_PROTECT_TOKENS = 40_000;
    /** prune 候选下限 token。 */
    public static final int DEF_PRUNE_MIN_TOKENS = 20_000;
    /** prune 跳过最近 user turn 数。 */
    public static final int DEF_PRUNE_SKIP_TURNS = 2;
    /** prune 豁免工具名（技能正文）。 */
    public static final String DEF_PRUNE_EXEMPT_TOOL = "read_skill";
    /** 送摘要的 head 上限（字符）。 */
    public static final int DEF_SUMMARY_HEAD_MAX_CHARS = 60_000;
    /** 工具输出送摘要取样上限（字符）。 */
    public static final int DEF_SUMMARY_TOOL_SAMPLE_CHARS = 2000;
    /** 摘要可用预算下限（tokens）。 */
    public static final int DEF_SUMMARY_USABLE_MIN_TOKENS = 8_000;
    /** tail 预算下限（tokens）。 */
    public static final int DEF_TAIL_BUDGET_MIN = 2_000;
    /** tail 预算上限（tokens）。 */
    public static final int DEF_TAIL_BUDGET_MAX = 8_000;
    /** tail 预算 = usable / 该除数。 */
    public static final int DEF_TAIL_BUDGET_DIVISOR = 4;

    // ---- token 估算 ----
    /** 字符≈token 除数（英文~4 字符/tk）。 */
    public static final int DEF_CHARS_PER_TOKEN = 4;

    // ---- ReminderInjector ----
    /** 死循环触发阈值。[OC DOOM_LOOP_THRESHOLD] */
    public static final int DEF_DOOM_LOOP_THRESHOLD = 3;

    // ---- InstructionFinder / PromptComposer ----
    /** AGENTS.md 向上查找最大层数。 */
    public static final int DEF_AGENTS_MAX_UPWARD = 12;
    /** 项目级指令文件名优先级。 */
    public static final String[] DEF_AGENTS_FILE_NAMES = {"AGENTS.md", "CLAUDE.md", "CONTEXT.md"};
    /** 全局指令文件相对 home 的路径。 */
    public static final String[] DEF_GLOBAL_INSTRUCTION_FILES = {".harness/config/AGENTS.md", ".claude/CLAUDE.md"};
    /** 技能扫描目录（system 侧清单，相对会话工作目录；与 read_skill 加载目录保持一致）。 */
    public static final String[] DEF_SYSTEM_SKILL_DIRS = {".harness/skills", ".claude/skills"};
    /** 全局技能目录（相对 home，会话级与进程级共用，任何工作目录都加载）。 */
    public static final String DEF_GLOBAL_SKILLS_DIR = ".harness/skills";
    /** 技能正文文件名。 */
    public static final String DEF_SKILL_FILE = "SKILL.md";

    private ContextDefaults() {
    }
}
