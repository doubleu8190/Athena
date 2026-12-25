package com.athena.graph.runtime;

import java.util.Locale;

public enum StreamMode {
    MESSAGES("messages"),
    UPDATES("updates"),
    CUSTOM("custom"),
    TRACE("trace");

    private final String value;

    StreamMode(String value) {
        this.value = value;
    }

    public String value() {
        return value;
    }

    public static StreamMode fromValue(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (StreamMode mode : values()) {
            if (mode.value.equals(normalized)) {
                return mode;
            }
        }
        return null;
    }
}
