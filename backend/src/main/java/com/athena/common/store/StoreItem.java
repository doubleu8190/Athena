package com.athena.common.store;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public record StoreItem(
        List<String> namespace,
        String key,
        Map<String, Object> value,
        Map<String, Object> metadata,
        Map<String, Object> acl,
        String embeddingRef,
        long version,
        Instant updatedAt) {
}
