package com.athena.graph.timetravel;

public enum ForkReason {
    ROOT("ROOT"),
    USER_EDIT("USER_EDIT"),
    USER_RETRY("USER_RETRY"),
    MODEL_SWITCH("MODEL_SWITCH"),
    ADMIN_DEBUG("ADMIN_DEBUG"),
    EVAL_REPLAY("EVAL_REPLAY");

    private final String value;

    ForkReason(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }

    public static ForkReason fromValue(String raw, ForkReason fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String normalized = raw.trim().toUpperCase();
        for (ForkReason reason : values()) {
            if (reason.value.equals(normalized)) {
                return reason;
            }
        }
        return fallback;
    }
}
