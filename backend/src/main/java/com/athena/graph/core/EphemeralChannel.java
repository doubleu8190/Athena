package com.athena.graph.core;

import java.util.List;
import java.util.Objects;

public record EphemeralChannel<T>(
        String name, int schemaVersion, Class<T> stateType, String codecId, boolean allowMultiple)
        implements Channel<T, T> {

    public EphemeralChannel {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(stateType, "stateType");
        if (schemaVersion < 1) {
            throw new IllegalArgumentException("schemaVersion must be >= 1");
        }
        if (codecId == null || codecId.isBlank()) {
            codecId = JacksonJsonStateCodec.defaultCodecId(stateType);
        }
    }

    public static <T> EphemeralChannel<T> single(String name, Class<T> stateType) {
        return new EphemeralChannel<>(
                name, 1, stateType, JacksonJsonStateCodec.defaultCodecId(stateType), false);
    }

    @Override
    public T initialValue() {
        return null;
    }

    @Override
    public T apply(T current, List<T> deltas) {
        if (deltas == null || deltas.isEmpty()) {
            return null;
        }
        if (!allowMultiple && deltas.size() > 1) {
            throw new InvalidConcurrentUpdateException(name, deltas.size());
        }
        return deltas.getLast();
    }

    @Override
    public boolean isEphemeral() {
        return true;
    }
}
