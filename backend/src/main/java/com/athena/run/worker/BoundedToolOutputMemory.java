package com.athena.run.worker;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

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
    public synchronized String putIfAbsent(String key, String value) {
        String existing = super.get(key);
        if (existing != null) {
            return existing;
        }
        put(key, value);
        return null;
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

    private void trimToLimits() {
        Iterator<Map.Entry<String, String>> iterator = entrySet().iterator();
        while (iterator.hasNext() && (size() > maxEntries || totalChars > maxChars)) {
            Map.Entry<String, String> eldest = iterator.next();
            totalChars -= eldest.getValue().length();
            iterator.remove();
        }
    }
}
