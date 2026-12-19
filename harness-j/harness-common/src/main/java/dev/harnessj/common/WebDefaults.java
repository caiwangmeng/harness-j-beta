package dev.harnessj.common;

/**
 * harness serve（Web 端）默认值：历史分页与回放视图的截断口径。[历史分页方案 §3.4]
 *
 * <p>这些数字同时被后端裁页与前端渲染引用，前端不再自带一套阈值——响应里回传
 * {@link #DEF_HISTORY_MAX_CHARS}，页面显示的"共 N 字符/行"以此为准，避免两套口径漂移。
 */
public final class WebDefaults {

    /**
     * /api/history 默认页大小（轮）。
     *
     * <p>一轮 = 一条 USER + 其后所有 ASSISTANT。取 8 轮 ≈ 130 条消息、截断后约 200KB，
     * 是「首屏可交互 < 300ms」这条验收线的经验值。
     */
    public static final int DEF_HISTORY_TURNS = 8;
    /**
     * /api/history 允许的页大小上限（轮）。超过即 clamp，防止 {@code turns=99999} 把全表扫请回来。
     */
    public static final int DEF_HISTORY_TURNS_MAX = 50;
    /**
     * 单页消息条数硬上限：轮数超宽（一轮里几百次工具调用）时先截到此，保护响应体。
     */
    public static final int DEF_HISTORY_MAX_MSGS = 240;
    /**
     * 单页响应体的字节闸门（条数上限之外的第二道闸）。
     *
     * <p>条数封顶挡不住"一条就很大"的情形：240 条 × 每条几个 4000 字段的 part 最坏可到 MB 级；
     * 而线上实测有一类会话是<b>一条用户提问 + 几百条工具往返</b>（只有 1 轮），按轮裁页切不开，
     * 8 轮那一页直接 464KB——已超过方案 §7-1 定的"首屏响应体 &lt; 300KB"验收线。
     * 超闸门时从页首（最老）丢起、始终保住最新那条，被丢的部分靠 {@code hasMore} 翻页取回。
     * 取 256KB 是为了给"信封 + 单条超大但必须保留"留出余量，稳定落在验收线 300KB 之下。
     */
    public static final int DEF_HISTORY_MAX_PAGE_BYTES = 256 * 1024;
    /**
     * 回放视图的字段截断阈值（字符）。落库真源不动，这里只切给浏览器的那份视图。
     */
    public static final int DEF_HISTORY_MAX_CHARS = 4000;
    /**
     * /api/raw 单条消息响应上限（字节）。超出直接拒绝而不是吐一个巨型响应——
     * 该接口的用途就是"点开一条看原文"，几 MB 的响应会把刚修掉的渲染卡顿换成下载卡顿。
     */
    public static final int DEF_RAW_MAX_BYTES = 512 * 1024;

    // ---- /api/rail（右缘速览栏的全会话轮次索引）[速览全量化方案 §2] ----

    /**
     * /api/rail 单页返回的轮数。一轮只回「提问首句 + 最终回答首句 + 轮首 seq」三行短文本，
     * 100 轮也就十几 KB，与 /api/history 一页 256KB 是两个量级 —— 这正是速览能"列全部"的前提：
     * 索引不进 DOM、不受渲染窗口封顶。
     */
    public static final int DEF_RAIL_TURNS = 100;
    /**
     * /api/rail 允许的页轮数上限。超过即 clamp，防 {@code turns=99999} 变成全表扫。
     */
    public static final int DEF_RAIL_TURNS_MAX = 500;
    /**
     * /api/rail 一次扫描的消息条数（比 {@link #DEF_HISTORY_MAX_MSGS} 大一档）。
     *
     * <p>索引页要的"轮数"多但"字节"少，按 history 的 240 条切会让一轮几百条工具的会话
     * 一次只出 1 轮、前端要发几十次请求才凑够一页。取 2000 条：918KB 的 379 条会话一次扫完，
     * 而 2000 条 × 每条只取头几个字符，序列化后仍在 KB 级。
     */
    public static final int DEF_RAIL_MAX_MSGS = 2000;
    /**
     * /api/rail 每句话的截断长度（字符）。取 260 与前端 {@code js/rail.js} 的 {@code LEAD} 严格同值：
     * 两侧喂给同一个 oneLine() 的原料长度一致，"已渲染的轮"与"历史索引行"的摘要才会一模一样。
     * 后端只做空白折叠 + 截断（压掉 markdown 记号是前端 oneLine() 的活，不两处各写一套）。
     */
    public static final int DEF_RAIL_LEAD_CHARS = 260;
    /**
     * /api/rail 响应体字节闸门。与 history 同机制（从页首即最老轮丢起、保住最新一轮），
     * 但预算小得多 —— 索引本就该是"轻"的，超闸门说明这一页轮数太多，丢老的自然由
     * {@code hasMore} + before 游标下一页取回。
     */
    public static final int DEF_RAIL_MAX_PAGE_BYTES = 64 * 1024;

    // ---- 本轮收尾登记（侧栏「已完成」角标 / 消息推送）----

    /**
     * serve 进程内最多保留几条「已收尾但未读」记录，超出丢最老的。
     *
     * <p>它是纯 UI 态（真值在 message 表里，随时可重放），所以宁可丢掉也不许无界增长：
     * 长期不重启的 serve + 几十个只跑不看的会话，不设闸就是一路攒到进程重启。
     * 50 远大于单人同时在跑的会话数，正常用不到淘汰。
     */
    public static final int DEF_DONE_MAX = 50;
    /** 收尾摘要（最后一句回答）的截断长度：侧栏 title 与推送正文用它，一行读完即可。 */
    public static final int DEF_DONE_ANSWER_CHARS = 90;
    /**
     * 取摘要时从会话尾部回看的消息条数。
     *
     * <p>必须小：{@code pageMessages} 会把命中行的整条 JSON 读进内存，而一轮的尾巴可能挂着
     * 巨型工具输出（几十万字符）。8 条足够覆盖「assistant(工具) → observation → assistant(答案)」
     * 这几步，再往前找就属于过度索取。
     */
    public static final int DEF_DONE_SCAN_MSGS = 8;

    private WebDefaults() {
    }
}
