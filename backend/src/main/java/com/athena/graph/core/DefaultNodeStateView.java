package com.athena.graph.core;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

public final class DefaultNodeStateView implements NodeStateView {

    private final Map<String, Object> values;
    private final Map<String, Long> versions;
    private final Map<String, Object> inputPayload;

    public DefaultNodeStateView(
            Map<String, Object> values,
            Map<String, Long> versions,
            Map<String, Object> inputPayload) {
        this.values = values == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(values));
        this.versions = versions == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(versions));
        this.inputPayload = inputPayload == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(inputPayload));
    }

    @Override
    public Object get(String channelName) {
        return values.get(channelName);
    }

    @Override
    public <T> T get(String channelName, Class<T> type) {
        Object value = values.get(channelName);
        if (value == null) {
            return null;
        }
        return type.cast(value);
    }

    @Override
    public long versionOf(String channelName) {
        return versions.getOrDefault(channelName, 0L);
    }

    @Override
    public Map<String, Object> inputPayload() {
        return inputPayload;
    }

    @Override
    public Map<String, Object> snapshot() {
        return values;
    }
}
