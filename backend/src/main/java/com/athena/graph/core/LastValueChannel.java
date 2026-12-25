package com.athena.graph.core;

import java.util.List;
import java.util.Objects;

public record LastValueChannel<T>(
        String name, int schemaVersion, Class<T> stateType, String codecId, T defaultValue)
        implements Channel<T, T> {

    public LastValueChannel {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(stateType, "stateType");
        if (schemaVersion < 1) {
            throw new IllegalArgumentException("schemaVersion must be >= 1");
        }
        if (codecId == null || codecId.isBlank()) {
            codecId = JacksonJsonStateCodec.defaultCodecId(stateType);
        }
    }

    public static <T> LastValueChannel<T> of(String name, Class<T> stateType) {
        return new LastValueChannel<>(
                name, 1, stateType, JacksonJsonStateCodec.defaultCodecId(stateType), null);
    }

    public static <T> LastValueChannel<T> of(String name, Class<T> stateType, T defaultValue) {
        return new LastValueChannel<>(
                name, 1, stateType, JacksonJsonStateCodec.defaultCodecId(stateType), defaultValue);
    }

    @Override
    public T initialValue() {
        return defaultValue;
    }

    @Override
    public T apply(T current, List<T> deltas) {
        if (deltas == null || deltas.isEmpty()) {
            return current;
        }
        if (deltas.size() > 1) {
            throw new InvalidConcurrentUpdateException(name, deltas.size());
        }
        return deltas.getFirst();
    }
}
