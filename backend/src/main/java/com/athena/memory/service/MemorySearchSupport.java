package com.athena.memory.service;

import com.athena.common.CommonUtils;

import com.athena.memory.model.MemoryModels;
import com.athena.memory.model.MemoryModels.SearchMemoriesOutcome;
import com.athena.memory.service.MemoryIndexService.SearchCandidatesResult;
import com.athena.preference.entity.UserMemoryEntity;
import com.athena.preference.mapper.UserMemoryMapper;
import com.athena.preference.model.PreferenceModels.UserMemoryListResponse;
import com.athena.preference.model.PreferenceModels.UserMemoryResponse;
import com.athena.project.entity.ProjectEntity;
import com.athena.project.mapper.ProjectMapper;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;

/**
 * 记忆混合检索、列表分页、Postgres 降级自愈补齐与项目名称解析辅助类。
 */
final class MemorySearchSupport {

        private final UserMemoryMapper memoryMapper;
        private final ProjectMapper projectMapper;
        private final MemoryIndexService memoryIndexService;

        private record IndexSearchResult(
                        List<UserMemoryEntity> rows, boolean degraded, String fallbackReason) {
        }

        MemorySearchSupport(
                        UserMemoryMapper memoryMapper,
                        ProjectMapper projectMapper,
                        MemoryIndexService memoryIndexService) {
                this.memoryMapper = memoryMapper;
                this.projectMapper = projectMapper;
                this.memoryIndexService = memoryIndexService;
        }

        @SuppressWarnings("null")
        UserMemoryListResponse listMemories(
                        String userId,
                        String scope,
                        String projectId,
                        String category,
                        Boolean pinned,
                        String query,
                        int page,
                        int pageSize) {
                if (page < 1 || pageSize < 1 || pageSize > MemoryModels.MAX_PAGE_SIZE) {
                        throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "memory_page_invalid");
                }
                String normalizedScope = MemoryQuerySupport.normalizeOptionalScopeFilter(scope);
                String normalizedProjectId = CommonUtils.trimToNull(projectId);
                String normalizedCategory = MemoryQuerySupport.normalizeOptionalCategory(category);
                String normalizedQuery = CommonUtils.trimToNull(query);

                LambdaQueryWrapper<UserMemoryEntity> wrapper = MemoryQuerySupport.buildListWrapper(
                                userId,
                                normalizedScope,
                                normalizedProjectId,
                                normalizedCategory,
                                pinned,
                                normalizedQuery);
                wrapper.orderByDesc(UserMemoryEntity::getPinned)
                                .orderByDesc(UserMemoryEntity::getUpdatedAt)
                                .orderByDesc(UserMemoryEntity::getId);

                Page<UserMemoryEntity> resultPage = memoryMapper.selectPage(new Page<>(page, pageSize), wrapper);
                List<UserMemoryEntity> rows = resultPage != null && resultPage.getRecords() != null
                                ? resultPage.getRecords()
                                : List.of();
                int total = resultPage != null ? (int) resultPage.getTotal() : rows.size();

                LambdaQueryWrapper<UserMemoryEntity> pinnedWrapper = MemoryQuerySupport.buildListWrapper(
                                userId,
                                normalizedScope,
                                normalizedProjectId,
                                normalizedCategory,
                                true,
                                normalizedQuery);
                Long pinnedCountRaw = memoryMapper.selectCount(pinnedWrapper);
                int pinnedCount = pinnedCountRaw != null ? pinnedCountRaw.intValue() : 0;

                Map<String, String> projectNames = resolveProjectNames(userId, rows);
                List<UserMemoryResponse> items = rows.stream()
                                .map(
                                                row -> MemoryService.toMemoryResponse(
                                                                row,
                                                                MemoryQuerySupport.lookupProjectName(
                                                                                projectNames, row.getProjectId())))
                                .toList();
                return new UserMemoryListResponse(
                                items,
                                total,
                                MemoryModels.MAX_MEMORIES_PER_USER,
                                page,
                                pageSize,
                                pinnedCount,
                                MemoryModels.MAX_PINNED_PER_SCOPE);
        }

        SearchMemoriesOutcome searchMemories(
                        String userId,
                        String projectId,
                        String query,
                        String scopeFilter,
                        String category,
                        Boolean pinnedFilter,
                        int limit,
                        long timeoutMs,
                        String effectiveTrialId) {
                String normalizedScope = MemoryQuerySupport.normalizeOptionalScopeFilter(scopeFilter);
                String effectiveScope = normalizedScope != null ? normalizedScope : "all";
                String normalizedCategory = MemoryQuerySupport.normalizeOptionalCategory(category);
                String activeProjectId = CommonUtils.trimToNull(projectId);
                String normalizedQuery = CommonUtils.trimToNull(query);
                if (normalizedQuery == null
                                || ("project".equals(effectiveScope) && activeProjectId == null)) {
                        return new SearchMemoriesOutcome(List.of(), false, null);
                }
                int safeLimit = Math.max(1, Math.min(MemoryModels.MAX_TOOL_SEARCH_LIMIT, limit));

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
                List<UserMemoryEntity> orderedRows = indexResult.rows();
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
                                        indexResult.degraded());
                }

                Map<String, String> projectNames = resolveProjectNames(userId, orderedRows);
                List<UserMemoryResponse> responses = orderedRows.stream()
                                .limit(safeLimit)
                                .map(
                                                row -> MemoryService.toMemoryResponse(
                                                                row,
                                                                MemoryQuerySupport.lookupProjectName(
                                                                                projectNames, row.getProjectId())))
                                .toList();
                return new SearchMemoriesOutcome(
                                responses, indexResult.degraded(), indexResult.fallbackReason());
        }

        @SuppressWarnings("null")
        ProjectEntity findActiveProject(String userId, String projectId) {
                if (projectId == null || projectId.isBlank()) {
                        return null;
                }
                return projectMapper.selectOne(
                                new LambdaQueryWrapper<ProjectEntity>()
                                                .eq(ProjectEntity::getId, projectId)
                                                .eq(ProjectEntity::getOwnerId, userId)
                                                .isNull(ProjectEntity::getDeletedAt));
        }

        String resolveProjectName(String userId, String projectId) {
                ProjectEntity project = findActiveProject(userId, projectId);
                return project != null ? project.getName() : null;
        }

        @SuppressWarnings("null")
        Map<String, String> resolveProjectNames(String userId, List<UserMemoryEntity> rows) {
                if (rows == null || rows.isEmpty()) {
                        return new HashMap<>();
                }
                Set<String> projectIds = rows.stream()
                                .map(UserMemoryEntity::getProjectId)
                                .filter(Objects::nonNull)
                                .filter(id -> !id.isBlank())
                                .collect(Collectors.toSet());
                if (projectIds.isEmpty()) {
                        return new HashMap<>();
                }
                List<ProjectEntity> projects = projectMapper.selectList(
                                new LambdaQueryWrapper<ProjectEntity>()
                                                .eq(ProjectEntity::getOwnerId, userId)
                                                .in(ProjectEntity::getId, projectIds)
                                                .isNull(ProjectEntity::getDeletedAt));
                Map<String, String> names = new LinkedHashMap<>();
                for (ProjectEntity project : projects) {
                        names.put(project.getId(), project.getName());
                }
                return names;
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
                if (!memoryIndexService.isAvailable()) {
                        return new IndexSearchResult(List.of(), true, "index_unavailable");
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
                                : hydrateOrderedCandidates(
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
                List<UserMemoryEntity> pgRows = memoryMapper.selectList(
                                MemoryQuerySupport.buildFallbackSearchWrapper(
                                                userId,
                                                activeProjectId,
                                                effectiveScope,
                                                normalizedCategory,
                                                pinnedFilter,
                                                normalizedQuery,
                                                safeLimit,
                                                effectiveTrialId));
                if (pgRows.isEmpty()) {
                        return existingRows;
                }
                Set<String> seenIds = new HashSet<>(existingRows.size());
                List<UserMemoryEntity> merged = new ArrayList<>(existingRows);
                for (UserMemoryEntity row : existingRows) {
                        seenIds.add(row.getId());
                }
                boolean canSelfHeal = effectiveTrialId == null && !degraded && memoryIndexService.isAvailable();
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

        private List<UserMemoryEntity> hydrateOrderedCandidates(
                        String userId,
                        String projectId,
                        String effectiveScope,
                        String normalizedCategory,
                        Boolean pinnedFilter,
                        List<String> candidateIds) {
                List<UserMemoryEntity> rows = memoryMapper.selectList(
                                MemoryQuerySupport.buildHydrateWrapper(
                                                userId,
                                                projectId,
                                                effectiveScope,
                                                normalizedCategory,
                                                pinnedFilter,
                                                candidateIds));
                Map<String, UserMemoryEntity> byId = new HashMap<>(rows.size());
                for (UserMemoryEntity row : rows) {
                        byId.put(row.getId(), row);
                }
                List<UserMemoryEntity> ordered = new ArrayList<>(candidateIds.size());
                for (String id : candidateIds) {
                        UserMemoryEntity row = byId.get(id);
                        if (row != null) {
                                ordered.add(row);
                        }
                }
                return ordered;
        }
}
