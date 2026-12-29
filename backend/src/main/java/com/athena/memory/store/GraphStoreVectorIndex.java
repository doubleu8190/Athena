package com.athena.memory.store;

import java.util.List;

public interface GraphStoreVectorIndex {

    GraphStoreVectorIndex NOOP = (namespacePrefix, query, topK) -> List.of();

    record ScoredRef(String namespacePath, String itemKey, double score) {}

    List<ScoredRef> search(String namespacePrefix, String query, int topK);

    default String upsert(String namespacePath, String itemKey, String searchText) {
        return null;
    }

    default void delete(String namespacePath, String itemKey) {
    }
}
