package com.athena.graph.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Supplier;

public record ReducerChannel<T, D>(
        String name,
        int schemaVersion,
        Class<T> stateType,
        Class<?> deltaType,
        String codecId,
        Supplier<T> initialSupplier,
        BiFunction<T, D, T> reducer)
        implements Channel<T, D> {

    public ReducerChannel {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(stateType, "stateType");
        Objects.requireNonNull(initialSupplier, "initialSupplier");
        Objects.requireNonNull(reducer, "reducer");
        if (deltaType == null) {
            deltaType = stateType;
        }
        if (schemaVersion < 1) {
            throw new IllegalArgumentException("schemaVersion must be >= 1");
        }
        if (codecId == null || codecId.isBlank()) {
            codecId = JacksonJsonStateCodec.defaultCodecId(stateType);
        }
    }

    public ReducerChannel(
            String name,
            int schemaVersion,
            Class<T> stateType,
            String codecId,
            Supplier<T> initialSupplier,
            BiFunction<T, D, T> reducer) {
        this(name, schemaVersion, stateType, stateType, codecId, initialSupplier, reducer);
    }

    public static <T, D> ReducerChannel<T, D> of(
            String name,
            Class<T> stateType,
            Supplier<T> initialSupplier,
            BiFunction<T, D, T> reducer) {
        return new ReducerChannel<>(
                name,
                1,
                stateType,
                stateType,
                JacksonJsonStateCodec.defaultCodecId(stateType),
                initialSupplier,
                reducer);
    }

    public static <T, D> ReducerChannel<T, D> of(
            String name,
            Class<T> stateType,
            Class<?> deltaType,
            Supplier<T> initialSupplier,
            BiFunction<T, D, T> reducer) {
        return new ReducerChannel<>(
                name,
                1,
                stateType,
                deltaType,
                JacksonJsonStateCodec.defaultCodecId(stateType),
                initialSupplier,
                reducer);
    }

    @SuppressWarnings("unchecked")
    public static <E> ReducerChannel<List<E>, Object> appendList(String name, Class<E> elementType) {
        Objects.requireNonNull(elementType, "elementType");
        return new ReducerChannel<>(
                name,
                1,
                (Class<List<E>>) (Class<?>) List.class,
                JacksonJsonStateCodec.LIST_CODEC_PREFIX + elementType.getName(),
                List::of,
                (current, delta) -> {
                    List<E> next = new ArrayList<>(current == null ? List.of() : current);
                    if (delta instanceof List<?> batch) {
                        for (Object item : batch) {
                            next.add((E) item);
                        }
                    } else if (delta != null) {
                        next.add((E) delta);
                    }
                    return List.copyOf(next);
                });
    }

    @Override
    public T initialValue() {
        return initialSupplier.get();
    }

    @Override
    public T apply(T current, List<D> deltas) {
        T accumulator = current != null ? current : initialValue();
        if (deltas == null || deltas.isEmpty()) {
            return accumulator;
        }
        for (D delta : deltas) {
            accumulator = reducer.apply(accumulator, delta);
        }
        return accumulator;
    }
}
