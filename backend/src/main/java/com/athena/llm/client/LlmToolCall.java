package com.athena.llm.client;

/**
 * 协议无关的统一工具调用记录。
 */
public record LlmToolCall(String id, String name, String argumentsJson) {

    public LlmToolCall {
        id = id != null ? id : "";
        name = name != null ? name : "";
        argumentsJson = argumentsJson != null ? argumentsJson : "";
    }
}
