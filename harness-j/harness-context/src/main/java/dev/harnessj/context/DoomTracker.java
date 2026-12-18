package dev.harnessj.context;

import dev.harnessj.common.ContextDefaults;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 空转探测：按「观测差分」判定一个调用是否在做无用功。
 *
 * <p><b>为什么不是"动作重复"</b>。旧实现判的是"同指纹连续 N 次"，在执行前无条件累加，
 * 既不看上一次返回了什么，又把 {@code cd /a && ls} 与 {@code cd /b && ls} 归一成同一指纹
 * （{@link ReminderInjector#fingerprint} 的粗归一）。后果是一个指标同时误报和漏报：
 * 正常的迭代验证（mvn/grep/sed 连跑）被判死循环，而真正的换皮空转
 * （{@code netstat → ss → lsof}）因动词不同永远不累加。实测库里 {@code bash/cd *}
 * 被人工批了 36 次、{@code doom_loop/*} 批了 25 次——机制没有产生过一次有效决策。
 *
 * <p><b>这里的判据</b>：一次调用的价值在于它是否带来新信息。同参数 + 同输出 ⇒ 再跑一次
 * 必然得到同样的答案，这才是可证伪的空转。输出变了就是在推进，计数立刻归零——
 * 于是 {@code BUILDING → BUILDING → SUCCESS} 这类轮询、以及"每次报错都不同"的调试迭代
 * 都不会被误伤。
 *
 * <p><b>为什么拦在执行前</b>：判据需要上一次的结果，所以检查发生在"本次执行前"——
 * 若历史已证明这个调用只会重复输出同样的东西，就不必再花真执行的成本去验证它。
 *
 * <p>per-run 实例（与 {@code AgentEngine.RunState} 同生命周期）：跨 run 保留会让
 * 上一个会话的失败计数串到下一个会话。非线程安全要求高并发——与旧 {@code rs.doom} 一致，
 * 用 ConcurrentHashMap 兜住并行工具调用。
 */
public final class DoomTracker {

    /** 同一调用「同参数同输出」已累计到该次数时，下一次不再执行。 */
    public static final int REPEAT_LIMIT = ContextDefaults.DEF_DOOM_LOOP_THRESHOLD;

    private final Map<String, State> seen = new ConcurrentHashMap<>();

    private record State(int repeats, String outputHash) {
    }

    /**
     * 执行前询问：这个调用是否已被证明只会重复同样的输出。
     *
     * @return 已累计的重复次数（{@code >= }{@link #REPEAT_LIMIT} 即应拦停）；无记录返回 0
     */
    public int repeats(String toolName, String args) {
        State s = seen.get(ReminderInjector.strictFingerprint(toolName, args));
        return s == null ? 0 : s.repeats();
    }

    /**
     * 执行后记账。输出与上次相同 → 重复计数 +1；不同 → 视为带来新信息，重置为 1。
     *
     * @return 本次之后的重复计数
     */
    public int record(String toolName, String args, String output) {
        String key = ReminderInjector.strictFingerprint(toolName, args);
        String oh = hash(output);
        State next = seen.merge(key, new State(1, oh),
                (old, fresh) -> old.outputHash().equals(oh)
                        ? new State(old.repeats() + 1, oh)   // 同样答案：空转 +1
                        : new State(1, oh));                  // 答案变了：在推进，重新计数
        return next.repeats();
    }

    /** 模型换招/换参数后旧计数即失效，无需保留（也防长 run 里 map 无界增长）。 */
    public void forget(String toolName, String args) {
        seen.remove(ReminderInjector.strictFingerprint(toolName, args));
    }

    public void reset() {
        seen.clear();
    }

    public int size() {
        return seen.size();
    }

    /** 输出可能很长（工具结果被截断前可达数十 KB），只取内容哈希做等价判定。 */
    private static String hash(String s) {
        return s == null ? "∅" : Integer.toHexString(s.hashCode());
    }
}
