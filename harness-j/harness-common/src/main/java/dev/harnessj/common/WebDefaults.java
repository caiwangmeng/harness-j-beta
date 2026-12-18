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

    private WebDefaults() {
    }
}
