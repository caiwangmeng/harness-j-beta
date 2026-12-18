package dev.harnessj.tool;

import com.fasterxml.jackson.databind.JsonNode;
import dev.harnessj.ctx.Ctx;

import java.nio.file.Path;
import java.util.Optional;

/**
 * 工具执行链上的横切扩展点。[JC F-16]
 *
 * <p><b>两个切面，语义边界很清楚</b>：
 * <ul>
 *   <li>{@link #before} —— <b>准入</b>：返回非 empty 即短路，理由作为 isError 结果回传模型自纠错
 *       （权限、限流、参数体检都走这里）；</li>
 *   <li>{@link #after} —— <b>收尾</b>：真实执行完成后调用（含抛异常的路径），可读可改写结果
 *       （计时、审计、输出改写都走这里）。</li>
 * </ul>
 *
 * <p><b>{@code after} 只在真执行过时触发</b>：未知工具、参数非法、{@code before} 拦截这三种情况
 * 根本没跑 {@code tool.execute}。若也给它们记一条「工具耗时」，就会把「审批没人点、等了 90 秒」
 * 混进「命令跑了 90 秒」—— 而这两个数恰恰是判断死循环时最必须分开的。
 *
 * <p><b>链式顺序</b>：{@code before} 按注册顺序（第一个拦下者赢），{@code after} 按<b>逆序</b>
 * （后注册者先收尾），与 servlet filter / OkHttp interceptor 的洋葱模型一致。横切者由此可以假设
 * 「我看到的是更内层已经处理完的结果」。
 *
 * <p><b>实现者必须非阻塞、且不得抛</b>：{@code after} 跑在引擎的工具执行线程上（可能是虚拟线程），
 * 抛异常会打断本轮 run。{@link ToolRegistry} 对每个回调都包了 try-catch 兜底，但别依赖它 ——
 * 计时/审计这类辅助逻辑失败就该静默降级，绝不能改变工具结果。要干慢活（写库、发通知）请自己丢后台线程。
 *
 * <p>两个方法都是 default，故本接口<b>不是</b>函数式接口，不能用 lambda 实现；只关心一侧时
 * 另一侧留空即可（新增切面不该强迫既有实现者改代码）。
 */
public interface ToolMiddleware {

    /**
     * 一次工具调用的身份。计时/审计类实现必须靠它配对，<b>不能按工具名配对</b>：同一批全只读的
     * 调用会在虚拟线程上并发执行（{@code AgentEngine#executeToolCalls}），两个 {@code bash} 并发时
     * 按名字配对必然串数据。
     *
     * @param ctx       调用上下文（子智能体内部是子会话的 Ctx；别往里写业务状态）
     * @param sessionId 发起该调用的会话（子智能体内部是子会话 id）
     * @param callId    模型给出的工具调用 id，会话内唯一
     * @param name      工具名
     */
    record Call(Ctx ctx, String sessionId, String callId, String name) {
    }

    /**
     * 执行前拦截。返回非 empty 即短路（isError 结果回传模型）。
     */
    default Optional<ToolOutput> before(Call call, JsonNode args, Path workDir) {
        return Optional.empty();
    }

    /**
     * 执行后收尾（含异常路径），可改写结果。
     *
     * <p><b>耗时由 registry 直接给出，而不是让实现者自己在 before/after 之间配对</b>：
     * {@code before} 拦截时 after 根本不会触发，配对表就会留下一条永不回收的记录；并发批又要自己
     * 管生命周期。registry 在 {@code tool.execute} 两侧用 {@code nanoTime} 测，给出的就是真实执行区间。
     *
     * @param execMs {@code tool.execute}（含统一截断）的耗时，单调时钟，不受系统改时间影响
     * @param out    工具结果。正常/异常均已归一成非 null（异常时是 isError 兜底文案），便于链式改写
     * @param error  工具抛出的原始异常；正常返回时为 null —— 给「按异常类型决定告警级别」这类实现用
     * @return 传给下一环的结果；返回 null 视为「不改写」，沿用入参 {@code out}
     */
    default ToolOutput after(Call call, long execMs, JsonNode args, Path workDir,
                             ToolOutput out, Throwable error) {
        return out;
    }
}
