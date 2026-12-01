package dev.harnessj.schema;

/**
 * 暴露给模型的工具 Schema。inputSchemaJson 为 JSON Schema 原文——引擎不解析，
 * 只有具体工具自己反序列化 arguments。[JC 约束2]
 */
public record ToolDefinition(String name, String description, String inputSchemaJson) {
}
