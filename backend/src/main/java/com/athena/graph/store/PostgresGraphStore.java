package com.athena.graph.store;

import com.athena.config.JacksonConfig;
import com.fasterxml.jackson.core.JsonProcessingException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

@Component
public class PostgresGraphStore implements GraphStore {

    private static final Logger log = LoggerFactory.getLogger(PostgresGraphStore.class);

    private final GraphStoreItemMapper mapper;
    private final GraphStoreVectorIndex vectorIndex;

    @Autowired
    public PostgresGraphStore(
            GraphStoreItemMapper mapper, @Nullable GraphStoreVectorIndex vectorIndex) {
        this.mapper = mapper;
        this.vectorIndex = vectorIndex;
    }

    public PostgresGraphStore(GraphStoreItemMapper mapper) {
        this(mapper, null);
    }

    @Override
    public StoreItem put(
            List<String> namespace,
            String key,
            Map<String, Object> value,
            Map<String, Object> metadata,
            Map<String, Object> acl) {
        List<String> normalized = normalizeNamespace(namespace);
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("GraphStore key must not be blank");
        }
        String nsPath = String.join("/", normalized);
        Map<String, Object> safeValue = value == null ? Map.of() : value;
        Map<String, Object> safeMetadata = metadata == null ? Map.of() : metadata;
        Map<String, Object> safeAcl = acl == null ? Map.of() : acl;

        GraphStoreItemEntity entity = new GraphStoreItemEntity();
        entity.setNamespace(normalized);
        entity.setNamespacePath(nsPath);
        entity.setItemKey(key);
        entity.setValue(safeValue);
        entity.setSearchText(buildSearchText(key, safeValue, safeMetadata));
        entity.setMetadata(safeMetadata);
        entity.setAcl(safeAcl);
        if (vectorIndex != null) {
            try {
                entity.setEmbeddingRef(vectorIndex.upsert(nsPath, key, entity.getSearchText()));
            } catch (Exception e) {
                log.warn("graph_store_vector_upsert_failed ns={} key={} err={}", nsPath, key, e.getMessage());
            }
        }
        mapper.upsertItem(entity);
        return toItem(mapper.selectByKey(nsPath, key));
    }

    @Override
    public Optional<StoreItem> get(
            List<String> namespace, String key, StoreAccessContext accessContext) {
        String nsPath = String.join("/", normalizeNamespace(namespace));
        GraphStoreItemEntity entity = mapper.selectByKey(nsPath, key);
        if (entity == null || !isAccessible(entity.getAcl(), accessContext)) {
            return Optional.empty();
        }
        return Optional.of(toItem(entity));
    }

    @Override
    public boolean delete(List<String> namespace, String key, StoreAccessContext accessContext) {
        String nsPath = String.join("/", normalizeNamespace(namespace));
        GraphStoreItemEntity entity = mapper.selectByKey(nsPath, key);
        if (entity == null || !isAccessible(entity.getAcl(), accessContext)) {
            return false;
        }
        boolean deleted = mapper.deleteByKey(nsPath, key) > 0;
        if (deleted && vectorIndex != null) {
            try {
                vectorIndex.delete(nsPath, key);
            } catch (Exception e) {
                log.warn("graph_store_vector_delete_failed ns={} key={} err={}", nsPath, key, e.getMessage());
            }
        }
        return deleted;
    }

    @Override
    public List<StoreItem> listByPrefix(
            List<String> namespacePrefix, int limit, StoreAccessContext accessContext) {
        String prefix = String.join("/", normalizeNamespace(namespacePrefix));
        int effectiveLimit = Math.max(1, limit);
        List<GraphStoreItemEntity> rows =
                mapper.selectByNamespacePrefix(prefix, prefix + "/%", effectiveLimit * 3);
        return rows.stream()
                .filter(row -> isAccessible(row.getAcl(), accessContext))
                .limit(effectiveLimit)
                .map(this::toItem)
                .toList();
    }

    @Override
    public List<StoreSearchHit> search(
            List<String> namespacePrefix,
            String query,
            Map<String, Object> filter,
            int topK,
            StoreAccessContext accessContext) {
        String prefix = String.join("/", normalizeNamespace(namespacePrefix));
        int limit = Math.max(1, topK);
        String q = query == null ? "" : query.trim();

        List<GraphStoreItemEntity> kwRows =
                q.isEmpty()
                        ? mapper.selectByNamespacePrefix(prefix, prefix + "/%", limit * 4)
                        : mapper.searchByPrefixAndQuery(
                                prefix, prefix + "/%", "%" + q + "%", limit * 4);

        Map<String, Double> rrfScores = new LinkedHashMap<>();
        Map<String, GraphStoreItemEntity> byId = new LinkedHashMap<>();

        int rank = 1;
        for (GraphStoreItemEntity row : kwRows) {
            if (!isAccessible(row.getAcl(), accessContext) || !matchesFilter(row.getMetadata(), filter)) {
                continue;
            }
            String id = row.getNamespacePath() + "|" + row.getItemKey();
            byId.put(id, row);
            rrfScores.merge(id, 1.0 / (60.0 + rank++), Double::sum);
        }

        if (vectorIndex != null && !q.isEmpty()) {
            mergeVectorHits(prefix, q, filter, limit * 2, accessContext, byId, rrfScores);
        }

        return rrfScores.entrySet().stream()
                .sorted(Map.Entry.<String, Double>comparingByValue(Comparator.reverseOrder()))
                .limit(limit)
                .map(e -> new StoreSearchHit(toItem(byId.get(e.getKey())), e.getValue()))
                .toList();
    }

    private void mergeVectorHits(
            String prefix,
            String query,
            Map<String, Object> filter,
            int candidateLimit,
            StoreAccessContext accessContext,
            Map<String, GraphStoreItemEntity> byId,
            Map<String, Double> rrfScores) {
        List<GraphStoreVectorIndex.ScoredRef> refs = vectorIndex.search(prefix, query, candidateLimit);
        int rank = 1;
        for (GraphStoreVectorIndex.ScoredRef ref : refs) {
            String id = ref.namespacePath() + "|" + ref.itemKey();
            GraphStoreItemEntity entity = byId.get(id);
            if (entity == null) {
                entity = mapper.selectByKey(ref.namespacePath(), ref.itemKey());
                if (entity == null
                        || !isAccessible(entity.getAcl(), accessContext)
                        || !matchesFilter(entity.getMetadata(), filter)) {
                    continue;
                }
                byId.put(id, entity);
            }
            rrfScores.merge(id, 1.0 / (60.0 + rank++), Double::sum);
        }
    }

    private List<String> normalizeNamespace(List<String> namespace) {
        if (namespace == null || namespace.isEmpty()) {
            throw new IllegalArgumentException("GraphStore namespace must not be empty");
        }
        List<String> result = new ArrayList<>(namespace.size());
        for (String segment : namespace) {
            if (segment == null || segment.isBlank() || segment.contains("/")) {
                throw new IllegalArgumentException("Invalid namespace segment: " + segment);
            }
            result.add(segment.trim());
        }
        return List.copyOf(result);
    }

    private boolean isAccessible(Map<String, Object> acl, StoreAccessContext ctx) {
        if (ctx == null) {
            return false;
        }
        if (ctx.superAdmin()) {
            return true;
        }
        if (acl == null || acl.isEmpty()) {
            return false;
        }
        if ("company".equalsIgnoreCase(String.valueOf(acl.get("visibility")))) {
            return true;
        }
        if (ctx.actorId() != null && ctx.actorId().equals(String.valueOf(acl.get("owner_id")))) {
            return true;
        }
        if (intersects(acl.get("department_ids"), ctx.departmentIds())) {
            return true;
        }
        return intersects(acl.get("role_ids"), ctx.roles());
    }

    private boolean intersects(Object rawList, Collection<String> allowed) {
        if (!(rawList instanceof List<?> list) || allowed == null || allowed.isEmpty()) {
            return false;
        }
        for (Object item : list) {
            if (allowed.contains(String.valueOf(item))) {
                return true;
            }
        }
        return false;
    }

    private boolean matchesFilter(Map<String, Object> metadata, Map<String, Object> filter) {
        if (filter == null || filter.isEmpty()) {
            return true;
        }
        Map<String, Object> safeMeta = metadata == null ? Map.of() : metadata;
        for (Map.Entry<String, Object> entry : filter.entrySet()) {
            if (!entry.getValue().equals(safeMeta.get(entry.getKey()))) {
                return false;
            }
        }
        return true;
    }

    private String buildSearchText(
            String key, Map<String, Object> value, Map<String, Object> metadata) {
        try {
            return key
                    + " "
                    + JacksonConfig.sharedJsonMapper().writeValueAsString(value)
                    + " "
                    + JacksonConfig.sharedJsonMapper().writeValueAsString(metadata);
        } catch (JsonProcessingException e) {
            return key + " " + value + " " + metadata;
        }
    }

    private StoreItem toItem(GraphStoreItemEntity entity) {
        return new StoreItem(
                entity.getNamespace(),
                entity.getItemKey(),
                entity.getValue() == null ? Map.of() : entity.getValue(),
                entity.getMetadata() == null ? Map.of() : entity.getMetadata(),
                entity.getAcl() == null ? Map.of() : entity.getAcl(),
                entity.getEmbeddingRef(),
                entity.getVersion() == null ? 1L : entity.getVersion(),
                entity.getUpdatedAt());
    }
}
