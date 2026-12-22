package com.athena.llm.client;

import java.util.Map;

/**
 * 协议无关的统一工具定义记录。
 */
public record LlmToolDefinition(
        String name, String description, Map<String, Object> inputSchema) {

    public LlmToolDefinition {
        name = name != null ? name : "";
        description = description != null ? description : "";
        inputSchema = inputSchema != null ? inputSchema : Map.of("type", "object");
    }
}
