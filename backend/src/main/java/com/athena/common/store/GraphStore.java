package com.athena.common.store;

import java.util.List;
import java.util.Map;
import java.util.Optional;

public interface GraphStore {

    StoreItem put(
            List<String> namespace,
            String key,
            Map<String, Object> value,
            Map<String, Object> metadata,
            Map<String, Object> acl);

    default StoreItem put(
            List<String> namespace,
            String key,
            Map<String, Object> value,
            Map<String, Object> metadata,
            Map<String, Object> acl,
            StoreAccessContext accessContext) {
        return put(namespace, key, value, metadata, acl);
    }

    Optional<StoreItem> get(
            List<String> namespace, String key, StoreAccessContext accessContext);

    boolean delete(List<String> namespace, String key, StoreAccessContext accessContext);

    List<StoreItem> listByPrefix(
            List<String> namespacePrefix, int limit, StoreAccessContext accessContext);

    List<StoreSearchHit> search(
            List<String> namespacePrefix,
            String query,
            Map<String, Object> filter,
            int topK,
            StoreAccessContext accessContext);
}
