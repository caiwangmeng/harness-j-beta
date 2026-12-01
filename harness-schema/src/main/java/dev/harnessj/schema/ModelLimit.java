package dev.harnessj.schema;

/**
 * 模型能力声明（token 计量单位）。溢出判定与 maxOutputTokens 预留都依赖它。
 * [OC transform.ts:18, overflow.ts:8-33]
 */
public record ModelLimit(int context, int input, int output) {

    /**
     * maxOutputTokens = min(model.limit.output, 32_000)，同时用作溢出预留量基准。[OC]
     */
    public static final int MAX_OUTPUT_CAP = 32_000;

    public int maxOutputTokens() {
        return output > 0 ? Math.min(output, MAX_OUTPUT_CAP) : 4_096;
    }
}
