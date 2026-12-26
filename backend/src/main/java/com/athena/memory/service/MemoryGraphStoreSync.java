package com.athena.memory.service;

import com.athena.common.store.GraphStore;
import com.athena.common.store.StoreAccessContext;
import com.athena.common.store.StoreItem;
import com.athena.common.store.StoreSearchHit;
import com.athena.preference.entity.UserMemoryEntity;
import com.athena.preference.enums.MemoryCategory;
import com.athena.preference.enums.MemoryScope;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class MemoryGraphStoreSync {

    private final GraphStore graphStore;
    private final MemoryRepository memoryRepository;

    @Autowired
    public MemoryGraphStoreSync(GraphStore graphStore, MemoryRepository memoryRepository) {
        this.graphStore = graphStore;
        this.memoryRepository = memoryRepository;
    }

    public void syncMemory(UserMemoryEntity row) {
        if (row == null || row.getUserId() == null) {
            return;
        }
        List<String> namespace = memoryNamespace(row);
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("id", row.getId());
        value.put("content", row.getContent() == null ? "" : row.getContent());
        value.put("scope", row.getScope() != null ? row.getScope().value() : MemoryScope.PERSONAL.value());
        value.put("category", row.getCategory() != null ? row.getCategory().value() : MemoryCategory.FACT.value());
        value.put("pinned", Boolean.TRUE.equals(row.getPinned()));
        if (row.getProjectId() != null) {
            value.put("project_id", row.getProjectId());
        }
        if (row.getUpdatedAt() != null) {
            value.put("updated_at", row.getUpdatedAt().toString());
        }
        graphStore.put(
                namespace,
                row.getId(),
                value,
                Map.of("source", "user_memory"),
                Map.of("owner_id", row.getUserId()),
                StoreAccessContext.user(row.getUserId(), "default", Set.of(), Set.of()));
    }

    public void deleteMemory(UserMemoryEntity row) {
        if (row == null || row.getUserId() == null) {
            return;
        }
        StoreAccessContext access = StoreAccessContext.user(row.getUserId(), "default", Set.of(), Set.of());
        graphStore.delete(memoryNamespace(row), row.getId(), access);
    }

    public void deleteProjectMemories(String userId, String projectId) {
        List<String> namespace = List.of("org", "default", "users", userId, "projects", projectId, "memories");
        StoreAccessContext access = StoreAccessContext.user(userId, "default", Set.of(), Set.of());
        List<StoreItem> items = graphStore.listByPrefix(namespace, 1000, access);
        for (StoreItem item : items) {
            graphStore.delete(item.namespace(), item.key(), access);
        }
    }

    public List<UserMemoryEntity> search(
            String userId,
            String activeProjectId,
            String effectiveScope,
            String normalizedCategory,
            Boolean pinnedFilter,
            String normalizedQuery,
            int safeLimit) {
        List<String> prefix = "project".equals(effectiveScope) && activeProjectId != null
                ? List.of("org", "default", "users", userId, "projects", activeProjectId, "memories")
                : List.of("org", "default", "users", userId);
        StoreAccessContext access = StoreAccessContext.user(userId, "default", Set.of(), Set.of());
        List<StoreSearchHit> hits = graphStore.search(
                prefix, normalizedQuery, Map.of(), safeLimit * 2, access);
        if (hits == null || hits.isEmpty()) {
            return List.of();
        }
        List<String> ids = hits.stream()
                .map(hit -> hit.item().key())
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (ids.isEmpty()) {
            return List.of();
        }
        List<UserMemoryEntity> entities = memoryRepository.findByUserAndIdsExcludingTrial(userId, ids);
        Map<String, UserMemoryEntity> byId = entities.stream()
                .collect(Collectors.toMap(UserMemoryEntity::getId, Function.identity(), (a, b) -> a));
        List<UserMemoryEntity> ordered = new ArrayList<>();
        for (String id : ids) {
            UserMemoryEntity row = byId.get(id);
            if (row == null) {
                continue;
            }
            if (!matchesMemoryFilters(row, effectiveScope, activeProjectId, normalizedCategory, pinnedFilter)) {
                continue;
            }
            ordered.add(row);
            if (ordered.size() >= safeLimit) {
                break;
            }
        }
        return ordered;
    }

    private static boolean matchesMemoryFilters(
            UserMemoryEntity row,
            String effectiveScope,
            String activeProjectId,
            String normalizedCategory,
            Boolean pinnedFilter) {
        if ("personal".equals(effectiveScope) && row.getScope() != MemoryScope.PERSONAL) {
            return false;
        }
        if ("project".equals(effectiveScope)
                && (row.getScope() != MemoryScope.PROJECT || !Objects.equals(activeProjectId, row.getProjectId()))) {
            return false;
        }
        if (normalizedCategory != null
                && (row.getCategory() == null || !normalizedCategory.equalsIgnoreCase(row.getCategory().value()))) {
            return false;
        }
        return pinnedFilter == null || Objects.equals(pinnedFilter, Boolean.TRUE.equals(row.getPinned()));
    }

    private static List<String> memoryNamespace(UserMemoryEntity row) {
        if (row.getScope() == MemoryScope.PROJECT
                && row.getProjectId() != null
                && !row.getProjectId().isBlank()) {
            return List.of("org", "default", "users", row.getUserId(), "projects", row.getProjectId(), "memories");
        }
        return List.of("org", "default", "users", row.getUserId(), "memories");
    }
}
