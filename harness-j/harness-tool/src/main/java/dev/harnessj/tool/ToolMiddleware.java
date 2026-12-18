package dev.harnessj.tool;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.Optional;

/**
 * 执行前拦截链。返回非 empty 即短路（拒绝），理由作为 isError 结果回传模型。[JC F-16]
 */
@FunctionalInterface
public interface ToolMiddleware {
    Optional<ToolOutput> before(String toolName, JsonNode args, Path workDir);
}
