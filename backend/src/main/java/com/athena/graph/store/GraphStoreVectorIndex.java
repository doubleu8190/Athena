package com.athena.graph.store;

import java.util.List;

public interface GraphStoreVectorIndex {

    record ScoredRef(String namespacePath, String itemKey, double score) {}

    List<ScoredRef> search(String namespacePrefix, String query, int topK);
}
