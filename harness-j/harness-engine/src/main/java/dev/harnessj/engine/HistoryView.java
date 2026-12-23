package dev.harnessj.engine;

import dev.harnessj.context.Compactor;
import dev.harnessj.llm.HistoryFlattener;
import dev.harnessj.schema.Message;

import java.util.List;

/**
 * 历史视图的<b>纯投影</b>（2026-12-22 拆分第三步）：输入消息列表 + 策略参数 → 输出视图/锚点。
 *
 * <p>本类<b>无字段、无 I/O</b>（对应拆分评估 §D3 的收口规矩）：不读 store、不读 WindowGauge 的
 * 缓存、不读 config。取数（workingMemory / ratio / watermark / viewProtectTurns）一律由
 * {@code AgentEngine} 完成后作为参数传入。理由有两条，第二条是硬的：
 * <ul>
 *   <li>视图与计量各自独立可测，不会因为互相回调而纠缠；</li>
 *   <li><b>复测口径与发送口径必须同源</b>（拍板① 第 1 条）。计量口径的唯一入口是这里
 *       {@link #normalize} 之后再 {@link #shape}，谁另起一条"我自己数一遍"的路，
 *       就会出现"复测说没超、发出去却 413"或反之。</li>
 * </ul>
 *
 * <p>刻意<b>不含</b> {@code visibleTools()}：工具可见性是权限过滤，与历史构建是两个变化原因。
 * 现在仍留在 {@code AgentEngine}（本类只经 {@code Hooks.visibleTools()} 被复测间接用到一次）；
 * 二阶段拆 {@code ToolGate}/{@code ToolDispatcher} 时它大概率独立成 {@code ToolVisibility}
 * —— 见拆分评估 §D5，<b>不属于</b>本文件既定的收尾动作，别在这里顺手加。
 * 也刻意不含 prune —— 那是 harness-context 的写侧动作，不属投影。
 */
final class HistoryView {

    private HistoryView() {
    }

    /**
     * 与 provider body 同源的规范化（prune 占位 / 孤儿剔除 / 中断合成）。
     * 计量、复测、发送三处都必须过这一步，否则分母口径分家（见类注释第二条）。
     */
    static List<Message> normalize(List<Message> msgs) {
        return HistoryFlattener.normalize(msgs);
    }

    /**
     * 按 id 字典序取该角色的最新一条 —— 注意<b>不是</b>取列表尾：
     * 视图里消息可能按插入序落，而 id 才是单调真相（{@code Ids.next()} + {@code Seq}）。
     */
    static Message last(List<Message> msgs, Message.Role role) {
        Message found = null;
        for (Message m : msgs) {
            if (m.role() == role && (found == null || m.id().compareTo(found.id()) > 0)) found = m;
        }
        return found;
    }

    /**
     * 同 {@link #last} 但排除 observation：工具回灌与引擎注入的用户侧提示都算"非真人轮"，
     * 不能当三重退出条件里"有新输入"的对手方 —— 否则每条工具结果都会让循环误判成需要重问。
     */
    static Message lastNonObservation(List<Message> msgs, Message.Role role) {
        Message found = null;
        for (Message m : msgs) {
            if (m.role() == role && !m.isObservation() && (found == null || m.id().compareTo(found.id()) > 0))
                found = m;
        }
        return found;
    }

    /**
     * 观测锚点：视图里最后一条<b>带实测 usage</b> 的 assistant。压缩摘要/中断占位等 usage=null 的消息
     * 不能当基线（否则把未度量过的旧值当真实占用）。[Codex history.rs:last_server_reported_usage_item_count]
     *
     * <p>另一条更隐蔽的规则：锚点必须<b>不早于视图里最近一次摘要</b>。压缩重写了历史，那次实测对应的
     * 是"被摘要掉的旧内容"，再拿它当基线会让页面压完仍显示高位（Crush 在 applyCheckpointCounters 里
     * 同样把计数换成压缩后的估算并标 estimated）。返回 null 即"当前视图没有可信实测基线"，整段按密度估。
     *
     * <p><b>null 的下游语义（拍板① 第 2 条）</b>：拿不到锚点时 WindowGauge 判"UNKNOWN"，
     * 压缩复测按<b>保守放行</b>处理（宁可多压一次，不可悄悄丢掉一次合法压缩）。
     *
     * <p>命名与 {@code WindowGauge.lastMeasuredUsage(sid)} 刻意分化：后者读 store（有 I/O），
     * 本函数是纯列表投影。两者只差一个词、极易被后人合并，故此处不留同名残留。
     */
    static Message anchorOf(List<Message> msgs) {
        Message found = null;
        for (Message m : msgs) {
            if (m.role() != Message.Role.ASSISTANT || m.usage() == null) continue;
            if (found == null || m.id().compareTo(found.id()) > 0) found = m;
        }
        if (found == null) return null;
        for (Message m : msgs) {
            if (m.summary() && m.id().compareTo(found.id()) > 0) return null;
        }
        return found;
    }

    /**
     * 一次整形的产物。刻意同时交出 {@code normalized} 与 {@code shaped} 两个列表 ——
     * 掩码计数靠"整形前后是否同一实例 + 逐槽引用比较"得出，只交一个列表就数不出来。
     *
     * <p>{@link #changed()} 用引用比较而非内容比较：依赖 {@link Compactor#compact} 的
     * "未越水位即返回入参同一实例"契约。这是省掉一次全表扫描的代价，也是
     * {@code view shaped} 日志/事件只在真改动时出现的根据。
     *
     * @param normalized 规范化后的列表（水位按它计）
     * @param shaped     整形后的列表（可能 == normalized）
     * @param rawCount   规范化<b>之前</b>的原始条数：{@code Events.ViewShaped} 第四参数用它，
     *                   不是 shaped.size() —— 页面要看到的是"这个会话历史有多长"而非"进 body 几条"。
     *                   搬动时别顺手改成一致，那是行为变更。
     */
    record View(List<Message> normalized, List<Message> shaped, int rawCount) {
        boolean changed() {
            return shaped != normalized;
        }

        int masked() {
            return maskedCount(normalized, shaped);
        }
    }

    /**
     * 视图整形：token 比例水位（usable×view_watermark_ratio，含下限）+ 按轮保护区。[JC F-12]
     * 先 {@link #normalize} 再整形（与计量/发送同契约）：已 prune 的 observation 按占位符计水位，
     * 掩码作用于真正进 body 的 observation 文本；调用方后续再 normalize 一次是幂等的。
     *
     * @param raw          system 段 + workingMemory 拼出的原始列表（本函数不做任何取数）
     * @param ratio        当前动态密度（由引擎从 WindowGauge 取好传入）
     * @param watermark    生效视图水位（同上）
     * @param protectTurns 保护区轮数（来自 config，由引擎取好传入）
     */
    static View shape(List<Message> raw, Compactor compactor, double ratio, int watermark, int protectTurns) {
        List<Message> normalized = normalize(raw);
        return new View(normalized, compactor.compact(normalized, ratio, watermark, protectTurns), raw.size());
    }

    /**
     * 整形是否真的改动了消息（用于计数与留痕）。
     * 依赖 {@link Compactor#compact} 的"未改动即返回同一实例"契约，故用引用比较逐项对账。
     */
    static int maskedCount(List<Message> before, List<Message> after) {
        int masked = 0;
        for (int i = 0; i < after.size() && i < before.size(); i++) {
            if (after.get(i) != before.get(i)) masked++;
        }
        return masked;
    }
}
