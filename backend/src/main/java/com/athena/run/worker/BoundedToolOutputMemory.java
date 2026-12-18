package com.athena.run.worker;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;

final class BoundedToolOutputMemory extends LinkedHashMap<String, String> {

    static final int DEFAULT_MAX_ENTRIES = 64;
    static final int DEFAULT_MAX_CHARS = 512 * 1024;

    private final int maxEntries;
    private final int maxChars;
    private long totalChars;

    BoundedToolOutputMemory() {
        this(DEFAULT_MAX_ENTRIES, DEFAULT_MAX_CHARS);
    }

    BoundedToolOutputMemory(int maxEntries, int maxChars) {
        super(16, 0.75f, true);
        this.maxEntries = Math.max(1, maxEntries);
        this.maxChars = Math.max(1, maxChars);
    }

    @Override
    public synchronized String get(Object key) {
        return super.get(key);
    }

    @Override
    public synchronized boolean containsKey(Object key) {
        return super.containsKey(key);
    }

    @Override
    public synchronized String put(String key, String value) {
        String previous = remove(key);
        if (value == null || value.length() > maxChars) {
            return previous;
        }
        super.put(key, value);
        totalChars += value.length();
        trimToLimits();
        return previous;
    }

    @Override
    public synchronized void putAll(Map<? extends String, ? extends String> map) {
        if (map == null || map.isEmpty()) {
            return;
        }
        for (Map.Entry<? extends String, ? extends String> entry : map.entrySet()) {
            put(entry.getKey(), entry.getValue());
        }
    }

    @Override
    public synchronized String putIfAbsent(String key, String value) {
        String existing = super.get(key);
        if (existing != null) {
            return existing;
        }
        put(key, value);
        return null;
    }

    @Override
    public synchronized String compute(
            String key, BiFunction<? super String, ? super String, ? extends String> remappingFunction) {
        Objects.requireNonNull(remappingFunction);
        String oldValue = super.get(key);
        String newValue = remappingFunction.apply(key, oldValue);
        if (newValue == null) {
            remove(key);
            return null;
        }
        put(key, newValue);
        return super.get(key);
    }

    @Override
    public synchronized String computeIfAbsent(
            String key, Function<? super String, ? extends String> mappingFunction) {
        Objects.requireNonNull(mappingFunction);
        String existing = super.get(key);
        if (existing != null) {
            return existing;
        }
        String newValue = mappingFunction.apply(key);
        if (newValue != null) {
            put(key, newValue);
            return super.get(key);
        }
        return null;
    }

    @Override
    public synchronized String computeIfPresent(
            String key, BiFunction<? super String, ? super String, ? extends String> remappingFunction) {
        Objects.requireNonNull(remappingFunction);
        String oldValue = super.get(key);
        if (oldValue == null) {
            return null;
        }
        String newValue = remappingFunction.apply(key, oldValue);
        if (newValue != null) {
            put(key, newValue);
            return super.get(key);
        }
        remove(key);
        return null;
    }

    @Override
    public synchronized String merge(
            String key,
            String value,
            BiFunction<? super String, ? super String, ? extends String> remappingFunction) {
        Objects.requireNonNull(value);
        Objects.requireNonNull(remappingFunction);
        String oldValue = super.get(key);
        String newValue = oldValue == null ? value : remappingFunction.apply(oldValue, value);
        if (newValue == null) {
            remove(key);
            return null;
        }
        put(key, newValue);
        return super.get(key);
    }

    @Override
    public synchronized String replace(String key, String value) {
        if (!super.containsKey(key)) {
            return null;
        }
        return put(key, value);
    }

    @Override
    public synchronized boolean replace(String key, String oldValue, String newValue) {
        if (!super.containsKey(key) || !Objects.equals(super.get(key), oldValue)) {
            return false;
        }
        put(key, newValue);
        return true;
    }

    @Override
    public synchronized String remove(Object key) {
        String removed = super.remove(key);
        if (removed != null) {
            totalChars -= removed.length();
        }
        return removed;
    }

    @Override
    public synchronized void clear() {
        super.clear();
        totalChars = 0L;
    }

    @Override
    public synchronized Set<Map.Entry<String, String>> entrySet() {
        return new LinkedHashSet<>(super.entrySet());
    }

    @Override
    public synchronized Collection<String> values() {
        return new ArrayList<>(super.values());
    }

    private void trimToLimits() {
        Iterator<Map.Entry<String, String>> iterator = super.entrySet().iterator();
        while (iterator.hasNext() && (size() > maxEntries || totalChars > maxChars)) {
            Map.Entry<String, String> eldest = iterator.next();
            totalChars -= eldest.getValue().length();
            iterator.remove();
        }
    }
}
