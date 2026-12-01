package dev.harnessj.engine;

import dev.harnessj.common.EngineDefaults;
import dev.harnessj.schema.ModelLimit;

import java.nio.file.Path;

/**
 * 引擎运行配置（由 cli 装配层从 config 文件 + 命令行解析而来）。[JC F-22][详细设计 §9/§12]
 */
public record EngineConfig(
        String model,
        ModelLimit limit,
        Path workDir,
        boolean enableThinking,
        boolean planMode,
        int maxTurns,            // 0 = 无硬上限
        long approvalTimeoutMs,  // 高危审批等待上限
        boolean continueLoopOnDeny
) {
    public static EngineConfig defaults(Path workDir, String model) {
        return new EngineConfig(model, new ModelLimit(EngineDefaults.DEF_CONTEXT_WINDOW, 0,
                        EngineDefaults.DEF_MODEL_OUTPUT_LIMIT), workDir,
                false, false, EngineDefaults.DEF_MAX_TURNS_UNLIMITED, EngineDefaults.DEF_APPROVAL_TIMEOUT_MS, false);
    }
}
