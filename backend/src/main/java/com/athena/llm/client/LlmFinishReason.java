package com.athena.llm.client;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.Locale;

/**
 * 跨协议归一化的模型生成结束原因枚举。
 */
public enum LlmFinishReason {
    STOP("stop"),
    TOOL_CALLS("tool_calls"),
    LENGTH("length"),
    CONTENT_FILTER("content_filter"),
    UNKNOWN("unknown");

    private final String value;

    LlmFinishReason(String value) {
        this.value = value;
    }

    @JsonValue
    public String value() {
        return value;
    }

    @JsonCreator
    public static LlmFinishReason fromValue(String raw) {
        if (raw == null || raw.isBlank()) {
            return UNKNOWN;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (LlmFinishReason reason : values()) {
            if (reason.value.equals(normalized)) {
                return reason;
            }
        }
        return UNKNOWN;
    }

    public static LlmFinishReason fromOpenAi(String raw) {
        if (raw == null || raw.isBlank()) {
            return UNKNOWN;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "stop" -> STOP;
            case "tool_calls", "function_call" -> TOOL_CALLS;
            case "length" -> LENGTH;
            case "content_filter" -> CONTENT_FILTER;
            default -> UNKNOWN;
        };
    }

    public static LlmFinishReason fromAnthropic(String raw) {
        if (raw == null || raw.isBlank()) {
            return UNKNOWN;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "end_turn", "stop_sequence", "pause_turn" -> STOP;
            case "tool_use" -> TOOL_CALLS;
            case "max_tokens" -> LENGTH;
            case "refusal" -> CONTENT_FILTER;
            default -> UNKNOWN;
        };
    }
}
