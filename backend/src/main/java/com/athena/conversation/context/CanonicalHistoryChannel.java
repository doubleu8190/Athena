package com.athena.conversation.context;

import com.athena.graph.core.JacksonJsonStateCodec;
import com.athena.graph.core.ReducerChannel;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class CanonicalHistoryChannel {

    public static final String DEFAULT_NAME = "canonical_history";

    private CanonicalHistoryChannel() {
    }

    public static ReducerChannel<List<CanonicalHistoryEntry>, Object> create() {
        return create(DEFAULT_NAME);
    }

    @SuppressWarnings("unchecked")
    public static ReducerChannel<List<CanonicalHistoryEntry>, Object> create(String name) {
        Objects.requireNonNull(name, "name");
        return new ReducerChannel<>(
                name,
                1,
                (Class<List<CanonicalHistoryEntry>>) (Class<?>) List.class,
                JacksonJsonStateCodec.LIST_CODEC_PREFIX + CanonicalHistoryEntry.class.getName(),
                List::of,
                CanonicalHistoryChannel::mergeEntries);
    }

    private static List<CanonicalHistoryEntry> mergeEntries(
            List<CanonicalHistoryEntry> current, Object delta) {
        Map<Long, CanonicalHistoryEntry> bySeq = new LinkedHashMap<>();
        if (current != null) {
            for (CanonicalHistoryEntry entry : current) {
                if (entry != null) {
                    bySeq.put(entry.seq(), entry);
                }
            }
        }
        if (delta instanceof List<?> batch) {
            for (Object item : batch) {
                if (item instanceof CanonicalHistoryEntry entry) {
                    bySeq.put(entry.seq(), entry);
                }
            }
        } else if (delta instanceof CanonicalHistoryEntry entry) {
            bySeq.put(entry.seq(), entry);
        }
        return bySeq.values().stream()
                .sorted(Comparator.comparingLong(CanonicalHistoryEntry::seq))
                .toList();
    }
}
