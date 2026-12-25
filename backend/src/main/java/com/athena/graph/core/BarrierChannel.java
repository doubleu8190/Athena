package com.athena.graph.core;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

public record BarrierChannel(
        String name, int schemaVersion, Set<String> expectedSources)
        implements Channel<BarrierState, String> {

    public BarrierChannel {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(expectedSources, "expectedSources");
        if (schemaVersion < 1) {
            throw new IllegalArgumentException("schemaVersion must be >= 1");
        }
        if (expectedSources.isEmpty()) {
            throw new IllegalArgumentException("BarrierChannel requires non-empty expectedSources");
        }
        expectedSources = Set.copyOf(expectedSources);
    }

    public static BarrierChannel of(String name, Set<String> expectedSources) {
        return new BarrierChannel(name, 1, expectedSources);
    }

    @Override
    public Class<BarrierState> stateType() {
        return BarrierState.class;
    }

    @Override
    public String codecId() {
        return JacksonJsonStateCodec.defaultCodecId(BarrierState.class);
    }

    @Override
    public BarrierState initialValue() {
        return BarrierState.empty();
    }

    @Override
    public BarrierState apply(BarrierState current, List<String> deltas) {
        BarrierState base = current != null ? current : BarrierState.empty();
        if (deltas == null || deltas.isEmpty()) {
            return base;
        }
        // 上一轮已就绪后再次收到到达信号时开启新一轮汇聚集合
        Set<String> next = base.ready()
                ? new LinkedHashSet<>()
                : new LinkedHashSet<>(base.arrivedSources());
        for (String source : deltas) {
            if (source != null && !source.isBlank()) {
                next.add(source);
            }
        }
        boolean ready = next.containsAll(expectedSources);
        return new BarrierState(next, ready);
    }
}
