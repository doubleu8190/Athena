package com.athena.memory.store;

import com.athena.common.store.GraphStore;
import com.athena.common.store.StoreAccessContext;
import com.athena.common.store.StoreItem;
import com.athena.common.store.StoreSearchHit;
import com.athena.config.JacksonConfig;
import com.fasterxml.jackson.core.JsonProcessingException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Component
public class PostgresGraphStore implements GraphStore {

    private static final Logger log = LoggerFactory.getLogger(PostgresGraphStore.class);

    private final GraphStoreItemMapper mapper;
    private final GraphStoreVectorIndex vectorIndex;

    @Autowired
    public PostgresGraphStore(GraphStoreItemMapper mapper, GraphStoreVectorIndex vectorIndex) {
        this.mapper = mapper;
        this.vectorIndex = vectorIndex != null ? vectorIndex : GraphStoreVectorIndex.NOOP;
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
        entity.setAcl(toAcl(safeAcl));
        try {
            entity.setEmbeddingRef(vectorIndex.upsert(nsPath, key, entity.getSearchText()));
        } catch (Exception e) {
            log.warn(
                    "graph_store_vector_upsert_failed ns={} key={} err={}",
                    nsPath,
                    key,
                    e.getMessage());
        }
        mapper.upsertItem(entity);
        return toItem(mapper.selectByKey(nsPath, key));
    }

    @Override
    public StoreItem put(
            List<String> namespace,
            String key,
            Map<String, Object> value,
            Map<String, Object> metadata,
            Map<String, Object> acl,
            StoreAccessContext accessContext) {
        List<String> normalized = normalizeNamespace(namespace);
        if (accessContext == null) {
            throw new SecurityException("GraphStore write requires StoreAccessContext");
        }
        String nsPath = String.join("/", normalized);
        Map<String, Object> effectiveAcl =
                validateAndNormalizeWriteAcl(normalized, nsPath, key, acl, accessContext);
        return put(normalized, key, value, metadata, effectiveAcl);
    }

    private Map<String, Object> validateAndNormalizeWriteAcl(
            List<String> normalized,
            String nsPath,
            String key,
            Map<String, Object> acl,
            StoreAccessContext ctx) {
        Map<String, Object> nextAcl =
                acl == null ? new LinkedHashMap<>() : new LinkedHashMap<>(acl);
        if (ctx.superAdmin()) {
            return nextAcl;
        }
        GraphStoreItemEntity existing = mapper.selectByKey(nsPath, key);
        if (existing != null && !isAccessible(existing.getAcl(), ctx)) {
            throw new SecurityException(
                    "Access denied updating GraphStore item: " + nsPath + "/" + key);
        }
        int usersIdx = normalized.indexOf("users");
        if (usersIdx >= 0 && usersIdx + 1 < normalized.size()) {
            String targetUserId = normalized.get(usersIdx + 1);
            if (ctx.actorId() == null || !ctx.actorId().equals(targetUserId)) {
                throw new SecurityException(
                        "Cross-user GraphStore write denied for namespace: " + nsPath);
            }
        }
        Object requestedOwner = nextAcl.get("owner_id");
        if (requestedOwner != null && !String.valueOf(requestedOwner).equals(ctx.actorId())) {
            throw new SecurityException("Cannot assign GraphStore item owner_id to another user");
        }
        if (nextAcl.isEmpty() && ctx.actorId() != null) {
            nextAcl.put("owner_id", ctx.actorId());
        }
        return nextAcl;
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
        if (deleted) {
            try {
                vectorIndex.delete(nsPath, key);
            } catch (Exception e) {
                log.warn(
                        "graph_store_vector_delete_failed ns={} key={} err={}",
                        nsPath,
                        key,
                        e.getMessage());
            }
        }
        return deleted;
    }

    @Override
    public List<StoreItem> listByPrefix(
            List<String> namespacePrefix, int limit, StoreAccessContext accessContext) {
        if (accessContext == null) {
            return List.of();
        }
        String prefix = String.join("/", normalizeNamespace(namespacePrefix));
        int effectiveLimit = Math.max(1, limit);
        List<GraphStoreItemEntity> rows =
                mapper.selectAccessibleByNamespacePrefix(
                        prefix,
                        prefix + "/%",
                        accessContext.superAdmin(),
                        accessContext.actorId(),
                        List.copyOf(accessContext.departmentIds()),
                        List.copyOf(accessContext.roles()),
                        effectiveLimit);
        return rows.stream().map(this::toItem).toList();
    }

    @Override
    public List<StoreSearchHit> search(
            List<String> namespacePrefix,
            String query,
            Map<String, Object> filter,
            int topK,
            StoreAccessContext accessContext) {
        if (accessContext == null) {
            return List.of();
        }
        String prefix = String.join("/", normalizeNamespace(namespacePrefix));
        int limit = Math.max(1, topK);
        String q = query == null ? "" : query.trim();

        List<String> deptIds = List.copyOf(accessContext.departmentIds());
        List<String> roles = List.copyOf(accessContext.roles());
        int fetchLimit = filter == null || filter.isEmpty() ? limit * 2 : limit * 4;
        List<GraphStoreItemEntity> kwRows =
                q.isEmpty()
                        ? mapper.selectAccessibleByNamespacePrefix(
                                prefix,
                                prefix + "/%",
                                accessContext.superAdmin(),
                                accessContext.actorId(),
                                deptIds,
                                roles,
                                fetchLimit)
                        : mapper.searchAccessibleByPrefixAndQuery(
                                prefix,
                                prefix + "/%",
                                "%" + q + "%",
                                accessContext.superAdmin(),
                                accessContext.actorId(),
                                deptIds,
                                roles,
                                fetchLimit);

        Map<String, Double> rrfScores = new LinkedHashMap<>();
        Map<String, GraphStoreItemEntity> byId = new LinkedHashMap<>();

        int rank = 1;
        for (GraphStoreItemEntity row : kwRows) {
            if (!matchesFilter(row.getMetadata(), filter)) {
                continue;
            }
            String id = row.getNamespacePath() + "|" + row.getItemKey();
            byId.put(id, row);
            rrfScores.merge(id, 1.0 / (60.0 + rank++), Double::sum);
        }

        if (!q.isEmpty()) {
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
        List<GraphStoreVectorIndex.ScoredRef> refs =
                vectorIndex.search(prefix, query, candidateLimit);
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

    private boolean isAccessible(StoreItemAcl acl, StoreAccessContext ctx) {
        if (ctx == null) {
            return false;
        }
        if (ctx.superAdmin()) {
            return true;
        }
        if (acl == null) {
            return false;
        }
        if ("company".equalsIgnoreCase(acl.visibility())) {
            return true;
        }
        if (ctx.actorId() != null && ctx.actorId().equals(acl.ownerId())) {
            return true;
        }
        if (intersects(acl.departmentIds(), ctx.departmentIds())) {
            return true;
        }
        return intersects(acl.roleIds(), ctx.roles());
    }

    private StoreItemAcl toAcl(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            return StoreItemAcl.EMPTY;
        }
        String visibility =
                raw.get("visibility") == null ? null : String.valueOf(raw.get("visibility"));
        String ownerId = raw.get("owner_id") == null ? null : String.valueOf(raw.get("owner_id"));
        List<String> departmentIds = toStringList(raw.get("department_ids"));
        List<String> roleIds = toStringList(raw.get("role_ids"));
        return new StoreItemAcl(visibility, ownerId, departmentIds, roleIds);
    }

    private Map<String, Object> fromAcl(StoreItemAcl acl) {
        if (acl == null) {
            return Map.of();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        if (acl.visibility() != null) {
            out.put("visibility", acl.visibility());
        }
        if (acl.ownerId() != null) {
            out.put("owner_id", acl.ownerId());
        }
        if (acl.departmentIds() != null && !acl.departmentIds().isEmpty()) {
            out.put("department_ids", acl.departmentIds());
        }
        if (acl.roleIds() != null && !acl.roleIds().isEmpty()) {
            out.put("role_ids", acl.roleIds());
        }
        return out;
    }

    private List<String> toStringList(Object raw) {
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item != null) {
                out.add(String.valueOf(item));
            }
        }
        return out;
    }

    private boolean intersects(List<String> list, Collection<String> allowed) {
        if (list == null || list.isEmpty() || allowed == null || allowed.isEmpty()) {
            return false;
        }
        for (String item : list) {
            if (allowed.contains(item)) {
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
                fromAcl(entity.getAcl()),
                entity.getEmbeddingRef(),
                entity.getVersion() == null ? 1L : entity.getVersion(),
                entity.getUpdatedAt());
    }
}
