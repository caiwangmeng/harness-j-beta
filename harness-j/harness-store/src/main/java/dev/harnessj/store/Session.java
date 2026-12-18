package dev.harnessj.store;

import dev.harnessj.common.StoreDefaults;
import java.time.Instant;

/**
 * 会话元数据。引擎无状态，Session 只是 id + workDir + 配置句柄 + 累计计量列。[JC F-11][详细设计 §4.2]
 *
 * <p>token 分档一律取模型回传的 usage 原值：{@code inputTokens} 为<b>未缓存</b>的输入，
 * 命中读/写缓存各占一列（Anthropic 的 input_tokens 本身就不含缓存；OpenAI 侧由 provider 减掉）。
 */
public record Session(String id, String workDir, String model, String title,
                      long turns, double totalCost,
                      long inputTokens, long cacheRead, long cacheWrite, long outputTokens,
                      Instant createdAt, Instant updatedAt) {

    public static Session create(String id, String workDir, String model) {
        Instant now = Instant.now();
        return new Session(id, workDir, model, StoreDefaults.DEF_SESSION_TITLE, 0, 0d, 0, 0, 0, 0, now, now);
    }

    /**
     * 本轮完整 prompt 占用 = 未缓存输入 + 缓存读 + 缓存写。
     */
    public long promptTokens() {
        return inputTokens + cacheRead + cacheWrite;
    }

    /**
     * 缓存命中率 [0,100]；无 prompt 记录时返回 -1（前端显示为「—」）。
     */
    public double cacheHitRate() {
        long p = promptTokens();
        return p <= 0 ? -1 : cacheRead * 100.0 / p;
    }

    public Session addUsage(double cost, long in, long cacheRd, long cacheWr, long out) {
        return new Session(id, workDir, model, title, turns, totalCost + cost,
                inputTokens + in, cacheRead + cacheRd, cacheWrite + cacheWr, outputTokens + out,
                createdAt, Instant.now());
    }

    /**
     * 轮次累计（引擎每轮 +1，子智能体回计 +N）；session 内只增不减。
     */
    public Session addTurns(long n) {
        return new Session(id, workDir, model, title, turns + n, totalCost, inputTokens, cacheRead,
                cacheWrite, outputTokens, createdAt, Instant.now());
    }

    public Session withTitle(String t) {
        return new Session(id, workDir, model, t, turns, totalCost, inputTokens, cacheRead, cacheWrite,
                outputTokens, createdAt, Instant.now());
    }

    public Session withWorkDir(String w) {
        return new Session(id, w, model, title, turns, totalCost, inputTokens, cacheRead, cacheWrite,
                outputTokens, createdAt, Instant.now());
    }
}
