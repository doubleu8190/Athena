package com.athena.graph.checkpoint.model;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.LinkedHashMap;
import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = true)
public final class EscalationPolicy {

    public static final EscalationPolicy EMPTY = new EscalationPolicy(null, null, null, Map.of());

    @JsonProperty("max_escalations")
    private Integer maxEscalations;

    @JsonProperty("fallback_action")
    private String fallbackAction;

    @JsonProperty("extend_seconds")
    private Long extendSeconds;

    private Map<String, Object> extra = new LinkedHashMap<>();

    public EscalationPolicy() {
    }

    public EscalationPolicy(
            Integer maxEscalations, String fallbackAction, Long extendSeconds, Map<String, Object> extra) {
        this.maxEscalations = maxEscalations;
        this.fallbackAction = fallbackAction;
        this.extendSeconds = extendSeconds;
        this.extra = extra == null ? new LinkedHashMap<>() : new LinkedHashMap<>(extra);
    }

    public Integer getMaxEscalations() {
        return maxEscalations;
    }

    public String getFallbackAction() {
        return fallbackAction;
    }

    public Long getExtendSeconds() {
        return extendSeconds;
    }

    @JsonAnyGetter
    public Map<String, Object> getExtra() {
        return extra;
    }

    @JsonAnySetter
    public void setExtra(String key, Object value) {
        this.extra.put(key, value);
    }

    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>(extra);
        if (maxEscalations != null) {
            out.put("max_escalations", maxEscalations);
        }
        if (fallbackAction != null) {
            out.put("fallback_action", fallbackAction);
        }
        if (extendSeconds != null) {
            out.put("extend_seconds", extendSeconds);
        }
        return out;
    }

    public static EscalationPolicy fromMap(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        Integer maxEscalations = raw.get("max_escalations") instanceof Number n ? n.intValue() : null;
        String fallbackAction = raw.get("fallback_action") instanceof String s ? s : null;
        Long extendSeconds = raw.get("extend_seconds") instanceof Number n ? n.longValue() : null;
        Map<String, Object> extra = new LinkedHashMap<>(raw);
        extra.remove("max_escalations");
        extra.remove("fallback_action");
        extra.remove("extend_seconds");
        return new EscalationPolicy(maxEscalations, fallbackAction, extendSeconds, extra);
    }
}
