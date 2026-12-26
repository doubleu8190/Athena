package com.athena.graph.checkpoint.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = true)
public record GraphRunUsage(
        @JsonProperty("input_tokens") Integer inputTokens,
        @JsonProperty("output_tokens") Integer outputTokens,
        @JsonProperty("total_tokens") Integer totalTokens,
        @JsonProperty("complete") Boolean complete,
        @JsonProperty("cached_input_tokens") Integer cachedInputTokens) {

    public static final GraphRunUsage EMPTY = new GraphRunUsage(null, null, null, null, null);

    public boolean isEmpty() {
        return inputTokens == null
                && outputTokens == null
                && totalTokens == null
                && complete == null
                && cachedInputTokens == null;
    }

    public static GraphRunUsage fromMap(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            return EMPTY;
        }
        return new GraphRunUsage(
                toInt(raw.get("input_tokens")),
                toInt(raw.get("output_tokens")),
                toInt(raw.get("total_tokens")),
                raw.get("complete") instanceof Boolean b ? b : null,
                toInt(raw.get("cached_input_tokens")));
    }

    private static Integer toInt(Object val) {
        if (val instanceof Number n) {
            return n.intValue();
        }
        if (val instanceof String s && !s.isBlank()) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }
}
