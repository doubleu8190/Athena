package com.athena.graph.core;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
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

    @SuppressWarnings("unchecked")
    public static <E> EphemeralChannel<List<E>> list(String name, Class<E> elementType) {
        Objects.requireNonNull(elementType, "elementType");
        return new EphemeralChannel<>(
                name,
                1,
                (Class<List<E>>) (Class<?>) List.class,
                JacksonJsonStateCodec.LIST_CODEC_PREFIX + elementType.getName(),
                true);
    }

    @Override
    public T initialValue() {
        return null;
    }

    @Override
    @SuppressWarnings("unchecked")
    public T apply(T current, List<T> deltas) {
        if (deltas == null || deltas.isEmpty()) {
            return null;
        }
        if (!allowMultiple && deltas.size() > 1) {
            throw new InvalidConcurrentUpdateException(name, deltas.size());
        }
        boolean collectAsList = allowMultiple
                && (List.class.isAssignableFrom(stateType)
                        || (deltas.size() > 1 && Object.class.equals(stateType)));
        if (collectAsList) {
            return (T) mergeDeltasToList(deltas);
        }
        return deltas.getLast();
    }

    private List<Object> mergeDeltasToList(List<T> deltas) {
        List<Object> merged = new ArrayList<>();
        for (T delta : deltas) {
            if (delta instanceof Collection<?> collection) {
                merged.addAll(collection);
            } else if (delta != null) {
                merged.add(delta);
            }
        }
        return Collections.unmodifiableList(merged);
    }

    @Override
    public boolean isEphemeral() {
        return true;
    }
}
