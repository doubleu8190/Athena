package com.athena.memory.service;

import com.athena.common.CommonUtils;
import com.athena.memory.model.MemoryModels;
import com.athena.memory.model.MemoryModels.SearchMemoriesOutcome;
import com.athena.memory.service.MemoryIndexService.SearchCandidatesResult;
import com.athena.preference.entity.UserMemoryEntity;
import com.athena.preference.model.PreferenceModels.UserMemoryResponse;
import com.athena.web.DomainException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
public class MemoryRetrievalService {

    private record IndexSearchResult(
            List<UserMemoryEntity> rows, boolean degraded, String fallbackReason) {
    }

    private final MemoryRepository memoryRepository;
    private final MemoryGraphStoreSync graphStoreSync;
    private final MemoryIndexService memoryIndexService;

    @Autowired
    public MemoryRetrievalService(
            MemoryRepository memoryRepository,
            MemoryGraphStoreSync graphStoreSync,
            MemoryIndexService memoryIndexService) {
        this.memoryRepository = memoryRepository;
        this.graphStoreSync = graphStoreSync;
        this.memoryIndexService = memoryIndexService;
    }

    public SearchMemoriesOutcome search(
            String userId,
            String projectId,
            String query,
            String scopeFilter,
            String category,
            Boolean pinnedFilter,
            int limit,
            long timeoutMs,
            boolean enforceMemoryEnabled,
            String evalTrialId) {
        String effectiveTrialId = CommonUtils.trimToNull(evalTrialId);
        if (effectiveTrialId == null && enforceMemoryEnabled && !memoryRepository.isMemoryEnabled(userId)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "user_memory_disabled");
        }
        String normalizedScope = MemoryRepository.normalizeOptionalScopeFilter(scopeFilter);
        String effectiveScope = normalizedScope != null ? normalizedScope : "all";
        String normalizedCategory = MemoryRepository.normalizeOptionalCategory(category);
        String activeProjectId = CommonUtils.trimToNull(projectId);
        String normalizedQuery = CommonUtils.trimToNull(query);
        if (normalizedQuery == null
                || ("project".equals(effectiveScope) && activeProjectId == null)) {
            return new SearchMemoriesOutcome(List.of(), false, null);
        }
        int safeLimit = Math.max(1, Math.min(MemoryModels.MAX_TOOL_SEARCH_LIMIT, limit));

        List<UserMemoryEntity> orderedRows = List.of();
        boolean degraded = false;
        String fallbackReason = null;

        if (effectiveTrialId == null) {
            orderedRows = graphStoreSync.search(
                    userId,
                    activeProjectId,
                    effectiveScope,
                    normalizedCategory,
                    pinnedFilter,
                    normalizedQuery,
                    safeLimit);
        }
        if (orderedRows.isEmpty()) {
            IndexSearchResult indexResult = searchIndexCandidates(
                    userId,
                    activeProjectId,
                    effectiveScope,
                    normalizedCategory,
                    pinnedFilter,
                    normalizedQuery,
                    safeLimit,
                    timeoutMs,
                    effectiveTrialId);
            orderedRows = indexResult.rows();
            degraded = indexResult.degraded();
            fallbackReason = indexResult.fallbackReason();
        }
        if (orderedRows.size() < safeLimit) {
            orderedRows = mergePostgresFallback(
                    orderedRows,
                    userId,
                    activeProjectId,
                    effectiveScope,
                    normalizedCategory,
                    pinnedFilter,
                    normalizedQuery,
                    safeLimit,
                    effectiveTrialId,
                    degraded);
        }

        Map<String, String> projectNames = memoryRepository.resolveProjectNames(userId, orderedRows);
        List<UserMemoryResponse> responses = orderedRows.stream()
                .limit(safeLimit)
                .map(
                        row -> MemoryService.toMemoryResponse(
                                row, MemoryRepository.lookupProjectName(projectNames, row.getProjectId())))
                .toList();
        return new SearchMemoriesOutcome(responses, degraded, fallbackReason);
    }

    private IndexSearchResult searchIndexCandidates(
            String userId,
            String activeProjectId,
            String effectiveScope,
            String normalizedCategory,
            Boolean pinnedFilter,
            String normalizedQuery,
            int safeLimit,
            long timeoutMs,
            String effectiveTrialId) {
        if (effectiveTrialId != null) {
            return new IndexSearchResult(List.of(), false, null);
        }
        SearchCandidatesResult candidates = memoryIndexService.searchCandidates(
                userId,
                activeProjectId,
                effectiveScope,
                normalizedCategory,
                pinnedFilter,
                normalizedQuery,
                safeLimit,
                timeoutMs);
        String fallbackReason = candidates.degraded() ? "qdrant_or_embedding_degraded" : null;
        List<UserMemoryEntity> rows = candidates.memoryIds().isEmpty()
                ? List.of()
                : memoryRepository.hydrateOrderedCandidates(
                        userId,
                        activeProjectId,
                        effectiveScope,
                        normalizedCategory,
                        pinnedFilter,
                        candidates.memoryIds());
        return new IndexSearchResult(rows, candidates.degraded(), fallbackReason);
    }

    private List<UserMemoryEntity> mergePostgresFallback(
            List<UserMemoryEntity> existingRows,
            String userId,
            String activeProjectId,
            String effectiveScope,
            String normalizedCategory,
            Boolean pinnedFilter,
            String normalizedQuery,
            int safeLimit,
            String effectiveTrialId,
            boolean degraded) {
        List<UserMemoryEntity> pgRows = memoryRepository.findFallbackCandidates(
                userId,
                activeProjectId,
                effectiveScope,
                normalizedCategory,
                pinnedFilter,
                normalizedQuery,
                safeLimit,
                effectiveTrialId);
        if (pgRows.isEmpty()) {
            return existingRows;
        }
        Set<String> seenIds = new HashSet<>(existingRows.size());
        List<UserMemoryEntity> merged = new ArrayList<>(existingRows);
        for (UserMemoryEntity row : existingRows) {
            seenIds.add(row.getId());
        }
        boolean canSelfHeal = effectiveTrialId == null && !degraded;
        for (UserMemoryEntity row : pgRows) {
            if (seenIds.add(row.getId())) {
                merged.add(row);
                // 当 Qdrant 健康但未命中该记录（如历史迁移记忆或索引失败）时，异步自愈补建索引
                if (canSelfHeal) {
                    memoryIndexService.indexMemoryAsync(row);
                }
            }
            if (merged.size() >= safeLimit) {
                break;
            }
        }
        return merged;
    }
}
