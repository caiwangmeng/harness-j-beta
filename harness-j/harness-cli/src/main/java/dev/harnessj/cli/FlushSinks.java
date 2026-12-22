package dev.harnessj.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.harnessj.common.FlushDefaults;
import dev.harnessj.common.FlushScope;
import dev.harnessj.log.Log;
import dev.harnessj.log.Logs;
import dev.harnessj.observability.FlushCoordinator;
import dev.harnessj.store.SessionStore;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 收尾报告的落地处（cli 侧）。
 *
 * <p><b>为什么放在 cli 而不是 observability</b>（CR-2）：observability 只该管"机制"，
 * 而这里做的是"把报告翻译成 event 表的 payload"——含 JSON 序列化与 {@code session_id} 归属口径，
 * 属于装配层的知识。更关键的是它要顺带把 {@code logs/} 的尾部读数塞进 payload，
 * 而那个目录由 cli 的 {@link RunLog} 持有；写进 observability 就会让观测层反向依赖入口层。
 *
 * <p>放在 cli 还有一层好处：核心模块（engine/store/observability）摘掉 cli 后照常编译，
 * 只是不再产生进程退出记录 —— 降级而非破裂，与 CR-11 的取向一致。
 */
final class FlushSinks {

    private static final Log log = Logs.get(FlushSinks.class);
    private static final ObjectMapper M = new ObjectMapper();

    private FlushSinks() {
    }

    /**
     * 把一轮收尾报告写进 {@code event} 表。
     *
     * <p>只在 {@link FlushScope#PROCESS_EXIT} 落库：run-end 每轮都会跑一次，落库会把 event 表
     * 灌成"每轮一行收尾噪声"（一个 200 轮的会话就是 200 行），把真正要查的退出记录埋掉。
     * run-end 的痕迹由 log 的 INFO 行承担即可 —— 它本来就是给人看的运维通道。
     *
     * <p>归属会话用 {@link FlushDefaults#PROCESS_SCOPE} 而不是某个真实会话：进程级事件不属于任何
     * 会话，也<b>不</b>顺手在 session 表建同 id 的行（那会让它出现在侧栏会话列表里，
     * 成为一个点不开、删不掉的假会话）。
     *
     * <p><b>刻意吞异常</b>：这是收尾链路的最后一环，报告自己写不进去时绝不能上抛 ——
     * 那样会把已经落好的数据在语义上"抹掉"（调用方会以为整轮 flush 失败并去重试），
     * 而日志里留 ERROR 才是事实。
     */
    static void reportExit(SessionStore store, FlushScope scope, FlushCoordinator.Report rep) {
        if (store == null || rep == null) return;
        if (scope != FlushScope.PROCESS_EXIT) {
            log.debug("flush 报告不落库 scope={} steps={}（run-end 只走日志通道）", scope.tag, rep.results().size());
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("scope", scope.tag);
        payload.put("at", rep.startedAt());
        payload.put("totalMs", rep.totalMs());
        payload.put("degraded", rep.degraded());
        payload.put("steps", rep.stepsMap());
        // pending 平铺到顶层（一轮收尾的属性，不属于任何步骤）：读库的人据此知道
        // "关流与 checkpoint 是在这条记录<b>之后</b>才跑的"，它们的留痕只能去日志尾行里找。
        payload.put("pending", rep.pending());
        payload.put("pid", ProcessHandle.current().pid());
        payload.put("logTails", RunLog.tailSummaries(FlushDefaults.DEF_LOG_TAIL_CHARS));
        try {
            store.appendEvent(FlushDefaults.PROCESS_SCOPE, FlushDefaults.EV_PROCESS_EXIT,
                    M.writeValueAsString(payload));
        } catch (Throwable bad) {
            // 报告落库失败：只留痕，不上抛（前面各步已经做完了）。
            log.error(bad, "flush 退出报告落库失败 steps={}", rep.describe());
        }
    }
}
