package com.athena.graph.checkpoint.model;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = true)
public final class InterruptRoutingPolicy {

    public static final InterruptRoutingPolicy EMPTY = new InterruptRoutingPolicy();

    @JsonProperty("mode")
    private String mode;

    @JsonProperty("approval_mode")
    private String approvalMode;

    @JsonProperty("timeout_action")
    private String timeoutAction;

    @JsonProperty("timeout_seconds")
    private Long timeoutSeconds;

    @JsonProperty("role_ids")
    private List<String> roleIds;

    @JsonProperty("actor_ids")
    private List<String> actorIds;

    @JsonProperty("escalation_policy")
    private EscalationPolicy escalationPolicy;

    private Map<String, Object> extra = new LinkedHashMap<>();

    public InterruptRoutingPolicy() {
    }

    public String getMode() {
        return mode;
    }

    public String getApprovalMode() {
        return approvalMode;
    }

    public String getTimeoutAction() {
        return timeoutAction;
    }

    public Long getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public List<String> getRoleIds() {
        return roleIds;
    }

    public List<String> getActorIds() {
        return actorIds;
    }

    public EscalationPolicy getEscalationPolicy() {
        return escalationPolicy;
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
        if (mode != null) {
            out.put("mode", mode);
        }
        if (approvalMode != null) {
            out.put("approval_mode", approvalMode);
        }
        if (timeoutAction != null) {
            out.put("timeout_action", timeoutAction);
        }
        if (timeoutSeconds != null) {
            out.put("timeout_seconds", timeoutSeconds);
        }
        if (roleIds != null) {
            out.put("role_ids", roleIds);
        }
        if (actorIds != null) {
            out.put("actor_ids", actorIds);
        }
        if (escalationPolicy != null) {
            out.put("escalation_policy", escalationPolicy.toMap());
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    public static InterruptRoutingPolicy fromMap(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            return EMPTY;
        }
        InterruptRoutingPolicy policy = new InterruptRoutingPolicy();
        policy.mode = raw.get("mode") instanceof String s ? s : null;
        policy.approvalMode = raw.get("approval_mode") instanceof String s ? s : null;
        policy.timeoutAction = raw.get("timeout_action") instanceof String s ? s : null;
        policy.timeoutSeconds = raw.get("timeout_seconds") instanceof Number n ? n.longValue() : null;
        policy.roleIds = raw.get("role_ids") instanceof List<?> l ? l.stream().map(String::valueOf).toList() : null;
        policy.actorIds = raw.get("actor_ids") instanceof List<?> l ? l.stream().map(String::valueOf).toList() : null;
        if (raw.get("escalation_policy") instanceof Map<?, ?> m) {
            policy.escalationPolicy = EscalationPolicy.fromMap((Map<String, Object>) m);
        }
        Map<String, Object> remaining = new LinkedHashMap<>(raw);
        remaining.remove("mode");
        remaining.remove("approval_mode");
        remaining.remove("timeout_action");
        remaining.remove("timeout_seconds");
        remaining.remove("role_ids");
        remaining.remove("actor_ids");
        remaining.remove("escalation_policy");
        policy.extra = remaining;
        return policy;
    }
}
