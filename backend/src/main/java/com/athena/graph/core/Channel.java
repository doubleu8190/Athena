package com.athena.graph.core;

import java.util.List;

public sealed interface Channel<T, D>
        permits LastValueChannel, ReducerChannel, EphemeralChannel, BarrierChannel {

    String name();

    int schemaVersion();

    Class<T> stateType();

    String codecId();

    T initialValue();

    T apply(T current, List<D> deltas);

    default boolean isEphemeral() {
        return false;
    }
}
