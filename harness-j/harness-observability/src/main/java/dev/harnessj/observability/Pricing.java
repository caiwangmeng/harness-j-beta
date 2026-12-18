package dev.harnessj.observability;

import java.util.Map;

/**
 * 单价表（$/M tokens，支持 per-model；对标 models.dev 定价，可外置 json 覆盖）。[JC F-19][OC getUsage]
 */
public final class Pricing {

    private static final Map<String, Price> DEFAULTS = Map.ofEntries(
            Map.entry("claude-sonnet", new Price(3.0, 15.0, 0.30)),
            Map.entry("claude-haiku", new Price(0.80, 4.0, 0.08)),
            Map.entry("claude-opus", new Price(15.0, 75.0, 1.50)),
            Map.entry("gpt-4o", new Price(2.5, 10.0, 1.25)),
            Map.entry("gpt-4.1", new Price(2.0, 8.0, 0.5)),
            Map.entry("o3", new Price(2.0, 8.0, 0.5)),
            Map.entry("deepseek", new Price(0.27, 1.10, 0.07)),
            Map.entry("glm-4", new Price(0.6, 0.6, 0.0)),
            Map.entry("qwen", new Price(0.5, 2.0, 0.0)),
            Map.entry("kimi", new Price(0.6, 2.5, 0.0)));

    private Pricing() {
    }

    /**
     * 子串模糊命中（glm-4.6 → glm-4）。未命中按免费记 0。
     */
    public static Price of(String model) {
        if (model == null) return Price.FREE;
        String m = model.toLowerCase();
        Price best = null;
        int bestLen = -1;
        for (var e : DEFAULTS.entrySet()) {
            if (m.contains(e.getKey()) && e.getKey().length() > bestLen) {
                best = e.getValue();
                bestLen = e.getKey().length();
            }
        }
        return best == null ? Price.FREE : best;
    }

    public static double cost(String model, long input, long cacheRead, long output) {
        Price p = of(model);
        return (input * p.input() + cacheRead * p.cacheRead() + output * p.output()) / 1_000_000.0;
    }

    public record Price(double input, double output, double cacheRead) {
        public static final Price FREE = new Price(0, 0, 0);
    }
}
