package dev.harnessj.common;

/**
 * 上下文层默认值：压缩水位线、prune 保护、token 估算口径等。
 */
public final class ContextDefaults {

    // ---- Compactor（发送前视图整形，token 比例口径） ----
    /** 视图整形触发水位 = usable × 该比例（token，动态 ratio）。须 < threshold，默认 0.30；可被 compaction.view_watermark_ratio 覆盖。 */
    public static final double DEF_VIEW_WATERMARK_RATIO = 0.30;
    /** 视图水位绝对下限（tokens），防极小窗口下 usable×ratio 过小导致每轮抖动。 */
    public static final int DEF_VIEW_WATERMARK_MIN_TOKENS = 12_000;
    /** 视图整形保护区轮数：最近 N 个 user 轮不整段掩码（仅温和掐头去尾）。可被 compaction.view_protect_turns 覆盖。 */
    public static final int DEF_VIEW_PROTECT_TURNS = 2;
    /** 远期工具输出超此长度即整段掩码（字符）。 */
    public static final int DEF_TOOL_RESULT_MASK_THRESHOLD = 8000;
    /**
     * 保护区单条工具输出超此即掐头去尾（字符）。
     * <p><b>须 &gt; {@link #DEF_TOOL_RESULT_MASK_THRESHOLD}</b>：两把尺子管的是不同操作，不是同一把尺子的两档——
     * 远期那条触发「整段掩码」（近乎全丢），保护区这条只触发「削中段、留头尾」。门槛更高才配得上"保护"：
     * 同一条 9000 字符输出，落在最近轮该整条留着（模型多半正在读它），落在两轮外就该清掉。
     * 8000~12000 这段"保护区不动手"的落差是保护本身，不是遗漏的缓冲带，勿顺手把它调回比掩码阈值小。
     * <p>另一侧下限：须大于裁剪后的地板长度（{@code MASK_HEAD + MASK_TAIL + 占位串}，
     * 即 {@link ConstantGuards#CLIPPED_FLOOR}，当前 2414），否则刚过线的样本被裁完反而更长，做负功。
     * <p>上述大小关系（规则 A–F）的唯一真源是 {@link ConstantGuards}，它在<b>启动时</b>由
     * {@code StartupGuards.checkConstantsOrDie()} 校验，违反即 exit 2；单测只是同一份判据的构建期镜像。
     * 改这些值前直接看 {@link ConstantGuards} 的注释即可——判据没写在这里，别去改测试迁就常量。
     */
    public static final int DEF_PROTECT_TOOLCAP = 12_000;
    /** 掩码时保留头部（字符）。 */
    public static final int DEF_MASK_HEAD = 1_200;
    /** 掩码时保留尾部（字符）。 */
    public static final int DEF_MASK_TAIL = 1_200;
    /** 远期推理折叠阈值（字符）。 */
    public static final int DEF_REASONING_FOLD_THRESHOLD = 120;

    // ---- SummaryCompactor / prune ----
    /** 触发压缩的水位线（占 usable 比例，usable 见 ContextBudget）。0=不启用比例口径，纯按 reserved 溢出判定。默认 0.6=用到 60% 即压。 */
    public static final double DEF_COMPACTION_THRESHOLD = 0.6;
    /** 尾部保护轮数下限（floor）：保护区至少覆盖最近 N 个 user 轮。≥1 可消灭「单条巨型消息→尾部清零」。0=纯 token 预算。 */
    public static final int DEF_COMPACTION_PROTECT_LAST_TURNS = 2;
    /** tail 默认预算 = usable × 该比例（软目标）。可被 compaction.tail_budget_ratio 覆盖，绝对值 tail_budget_tokens 优先。 */
    public static final double DEF_TAIL_BUDGET_RATIO = 0.10;
    /** tail 保护区上限（ceiling）= usable × 该比例。可被 tail_ceiling_ratio 覆盖，绝对值 tail_ceiling_tokens 优先。 */
    public static final double DEF_TAIL_CEILING_RATIO = 0.20;
    /** prune 保护最近 token（绝对值覆盖；&gt;0 时优先于 prune_protect_ratio）。 */
    public static final int DEF_PRUNE_PROTECT_TOKENS = 40_000;
    /** prune 最近保护区 = usable×该比例（P1-3/4：与摘要/视图同基数）。默认 0.2（200k 下 ≈40k，与旧固定值持平）。 */
    public static final double DEF_PRUNE_PROTECT_RATIO = 0.2;
    /** prune 候选下限 token。 */
    public static final int DEF_PRUNE_MIN_TOKENS = 20_000;
    /** prune 跳过最近 user turn 数。 */
    public static final int DEF_PRUNE_SKIP_TURNS = 2;
    /** prune 豁免工具名（技能正文）。 */
    public static final String DEF_PRUNE_EXEMPT_TOOL = "read_skill";
    /** 送摘要的 head 上限（字符）。 */
    public static final int DEF_SUMMARY_HEAD_MAX_CHARS = 60_000;
    /** 工具输出送摘要取样上限（字符）。 */
    public static final int DEF_SUMMARY_TOOL_SAMPLE_CHARS = 3_000;
    /** 摘要可用预算下限（tokens）。 */
    public static final int DEF_SUMMARY_USABLE_MIN_TOKENS = 8_000;
    /** tail 预算下限（tokens）：usable 很小时 tailBudget 至少保这么多。 */
    public static final int DEF_TAIL_BUDGET_MIN = 2_000;

    // ---- token 估算 ----
    /** 字符≈token 除数（英文~4 字符/tk）。静态兜底口径，动态 ratio 上线后仅余摘要头尾截断等处引用。 */
    public static final int DEF_CHARS_PER_TOKEN = 4;

    // ---- 动态 Tokenizer（chars→tokens 密度采样，定稿方案）----
    /** 指数衰减系数：每采一个样本，旧累计值 ×λ，早期样本影响随样本量自动退让。 */
    public static final double DEF_TOKEN_RATIO_DECAY = 0.8;
    /** 冷启动先验等效字符量（S_c 初值）。 */
    public static final double DEF_TOKEN_RATIO_PRIOR_CHARS = 20_000;
    /** 冷启动密度（tokens/char）：S_t 初值 = PRIOR_CHARS×该值；短会话由它主导。 */
    public static final double DEF_TOKEN_RATIO_PRIOR = 0.5;
    /** 密度钳制下限（防异常样本把估算压没）。 */
    public static final double DEF_TOKEN_RATIO_MIN = 0.2;
    /** 密度钳制上限。 */
    public static final double DEF_TOKEN_RATIO_MAX = 1.2;
    /** 判定侧增量安全余量：只乘在增量上，usage 真实值不放大。 */
    public static final double DEF_TOKEN_RATIO_MARGIN = 1.15;
    /** 整段估算（无实测锚点）的安全余量：基线本身也是估的，触发线收紧（CTX-01）。 */
    public static final double DEF_TOKEN_RATIO_MARGIN_ESTIMATED = 1.25;
    /** 有效样本最小字符数：低于此视作噪声，直接跳过（不衰减也不计入）。 */
    public static final int DEF_TOKEN_RATIO_MIN_SAMPLE_CHARS = 500;

    // ---- ReminderInjector / DoomTracker ----
    /** 死循环触发阈值。[OC DOOM_LOOP_THRESHOLD] */
    public static final int DEF_DOOM_LOOP_THRESHOLD = 3;
    /**
     * 单个 run 内允许多少次「空转拦停」，超过即终止本轮而不是继续烧 turn。
     * 拦停本身是即时 DENY（不再等人点审批），模型若无视硬证据原样重试，
     * 无界重试会把整轮预算烧光——这条是兜底闸。
     */
    public static final int DEF_DOOM_DENY_BUDGET = 3;

    // ---- InstructionFinder / PromptComposer ----
    /** AGENTS.md 向上查找最大层数。 */
    public static final int DEF_AGENTS_MAX_UPWARD = 12;
    /** 项目级指令文件名优先级。 */
    public static final String[] DEF_AGENTS_FILE_NAMES = {"AGENTS.md", "CLAUDE.md", "CONTEXT.md"};
    /** 全局指令文件相对 home 的路径。 */
    public static final String[] DEF_GLOBAL_INSTRUCTION_FILES = {".harness/config/AGENTS.md", ".claude/CLAUDE.md"};
    /** 技能扫描目录（system 侧清单，相对会话工作目录；与 read_skill 加载目录保持一致）。 */
    public static final String[] DEF_SYSTEM_SKILL_DIRS = {".harness/skills", ".claude/skills", ".opencode/skills"};
    /** 全局技能目录（相对 home，会话级与进程级共用，任何工作目录都加载）。 */
    public static final String DEF_GLOBAL_SKILLS_DIR = ".harness/skills";
    /** 技能正文文件名。 */
    public static final String DEF_SKILL_FILE = "SKILL.md";

    private ContextDefaults() {
    }
}
