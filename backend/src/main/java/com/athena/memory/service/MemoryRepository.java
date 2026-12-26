package com.athena.memory.service;

import com.athena.memory.model.MemoryModels;
import com.athena.org.entity.UserEntity;
import com.athena.org.service.UserLookupService;
import com.athena.preference.entity.UserMemoryEntity;
import com.athena.preference.entity.UserWorkProfileEntity;
import com.athena.preference.enums.MemoryCategory;
import com.athena.preference.enums.MemoryScope;
import com.athena.preference.mapper.UserMemoryMapper;
import com.athena.preference.mapper.UserWorkProfileMapper;
import com.athena.project.entity.ProjectEntity;
import com.athena.project.mapper.ProjectMapper;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
public class MemoryRepository {

    private final UserMemoryMapper memoryMapper;
    private final UserWorkProfileMapper profileMapper;
    private final UserLookupService userLookupService;
    private final ProjectMapper projectMapper;

    @Autowired
    public MemoryRepository(
            UserMemoryMapper memoryMapper,
            UserWorkProfileMapper profileMapper,
            UserLookupService userLookupService,
            ProjectMapper projectMapper) {
        this.memoryMapper = memoryMapper;
        this.profileMapper = profileMapper;
        this.userLookupService = userLookupService;
        this.projectMapper = projectMapper;
    }

    public boolean isMemoryEnabled(String userId) {
        UserWorkProfileEntity profile = profileMapper.selectById(userId);
        return profile == null || Boolean.TRUE.equals(profile.getMemoryEnabled());
    }

    public Page<UserMemoryEntity> selectPage(
            String userId,
            String scope,
            String projectId,
            String category,
            Boolean pinned,
            String query,
            int page,
            int pageSize) {
        LambdaQueryWrapper<UserMemoryEntity> wrapper = buildListWrapper(
                userId, scope, projectId, category, pinned, query);
        wrapper.orderByDesc(UserMemoryEntity::getPinned)
                .orderByDesc(UserMemoryEntity::getUpdatedAt)
                .orderByDesc(UserMemoryEntity::getId);
        return memoryMapper.selectPage(new Page<>(page, pageSize), wrapper);
    }

    public int countPinned(
            String userId, String scope, String projectId, String category, String query) {
        LambdaQueryWrapper<UserMemoryEntity> pinnedWrapper = buildListWrapper(
                userId, scope, projectId, category, true, query);
        Long pinnedCountRaw = memoryMapper.selectCount(pinnedWrapper);
        return pinnedCountRaw != null ? pinnedCountRaw.intValue() : 0;
    }

    public UserMemoryEntity findDuplicate(
            String userId,
            String scope,
            String projectId,
            String normalizedContent,
            String evalTrialId) {
        return memoryMapper.selectOne(
                buildDuplicateWrapper(userId, scope, projectId, normalizedContent, evalTrialId));
    }

    public void insert(UserMemoryEntity entity) {
        memoryMapper.insert(entity);
    }

    public void updateById(UserMemoryEntity entity) {
        memoryMapper.updateById(entity);
    }

    public void deleteById(String memoryId) {
        memoryMapper.deleteById(memoryId);
    }

    @SuppressWarnings("null")
    public void deleteProjectMemories(String userId, String projectId) {
        memoryMapper.delete(
                new LambdaQueryWrapper<UserMemoryEntity>()
                        .eq(UserMemoryEntity::getUserId, userId)
                        .eq(UserMemoryEntity::getScope, MemoryScope.PROJECT.value())
                        .eq(UserMemoryEntity::getProjectId, projectId));
    }

    public List<UserMemoryEntity> findScopedRows(
            String userId, String projectId, Boolean pinned, String evalTrialId) {
        return memoryMapper.selectList(
                buildScopedRowsWrapper(userId, projectId, pinned, evalTrialId));
    }

    @SuppressWarnings("null")
    public List<UserMemoryEntity> findByUserAndIdsExcludingTrial(String userId, List<String> ids) {
        return memoryMapper.selectList(
                new LambdaQueryWrapper<UserMemoryEntity>()
                        .eq(UserMemoryEntity::getUserId, userId)
                        .in(UserMemoryEntity::getId, ids)
                        .isNull(UserMemoryEntity::getEvalTrialId));
    }

    public List<UserMemoryEntity> findFallbackCandidates(
            String userId,
            String projectId,
            String effectiveScope,
            String category,
            Boolean pinnedFilter,
            String query,
            int limit,
            String evalTrialId) {
        return memoryMapper.selectList(
                buildFallbackSearchWrapper(
                        userId, projectId, effectiveScope, category, pinnedFilter, query, limit, evalTrialId));
    }

    public List<UserMemoryEntity> hydrateOrderedCandidates(
            String userId,
            String projectId,
            String effectiveScope,
            String normalizedCategory,
            Boolean pinnedFilter,
            List<String> candidateIds) {
        List<UserMemoryEntity> rows = memoryMapper.selectList(
                buildHydrateWrapper(
                        userId, projectId, effectiveScope, normalizedCategory, pinnedFilter, candidateIds));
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

    public void lockUserForMemoryWrite(String userId) {
        // 锁定用户行，串行化同一用户的配额校验与精确去重写入
        UserEntity lockedUser = userLookupService.lockByIdForUpdate(userId);
        if (lockedUser == null) {
            throw new DomainException(HttpStatus.UNAUTHORIZED, "user_not_found");
        }
    }

    public UserMemoryEntity lockAccessibleMemory(
            String userId,
            String activeProjectId,
            boolean enforceProjectScope,
            String evalTrialId,
            String memoryId) {
        UserMemoryEntity row = memoryMapper.selectOne(
                buildLockRowWrapper(userId, memoryId, evalTrialId));
        if (row == null
                || (enforceProjectScope && !isRowAccessibleInProject(row, activeProjectId))) {
            throw new DomainException(HttpStatus.NOT_FOUND, "user_memory_not_found");
        }
        return row;
    }

    @SuppressWarnings("null")
    public void ensureTotalQuota(String userId, String evalTrialId) {
        LambdaQueryWrapper<UserMemoryEntity> totalWrapper = new LambdaQueryWrapper<UserMemoryEntity>()
                .eq(UserMemoryEntity::getUserId, userId);
        applyTrialScope(totalWrapper, evalTrialId);
        Long totalCount = memoryMapper.selectCount(totalWrapper);
        if (totalCount != null && totalCount >= MemoryModels.MAX_MEMORIES_PER_USER) {
            throw new DomainException(HttpStatus.CONFLICT, "user_memory_limit_reached");
        }
    }

    public void ensurePinnedQuota(
            String userId, String scope, String projectId, String evalTrialId) {
        Long pinnedCount = memoryMapper.selectCount(
                buildPinnedQuotaWrapper(userId, scope, projectId, evalTrialId));
        if (pinnedCount != null && pinnedCount >= MemoryModels.MAX_PINNED_PER_SCOPE) {
            throw new DomainException(HttpStatus.CONFLICT, "memory_pinned_limit_reached");
        }
    }

    @SuppressWarnings("null")
    public ProjectEntity findActiveProject(String userId, String projectId) {
        if (projectId == null || projectId.isBlank()) {
            return null;
        }
        return projectMapper.selectOne(
                new LambdaQueryWrapper<ProjectEntity>()
                        .eq(ProjectEntity::getId, projectId)
                        .eq(ProjectEntity::getOwnerId, userId)
                        .isNull(ProjectEntity::getDeletedAt));
    }

    public String resolveProjectName(String userId, String projectId) {
        ProjectEntity project = findActiveProject(userId, projectId);
        return project != null ? project.getName() : null;
    }

    @SuppressWarnings("null")
    public Map<String, String> resolveProjectNames(String userId, List<UserMemoryEntity> rows) {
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

    public static String normalizeOptionalScopeFilter(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if ("all".equals(normalized)
                || "personal".equals(normalized)
                || "project".equals(normalized)) {
            return normalized;
        }
        throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "memory_scope_invalid");
    }

    public static String normalizeOptionalCategory(String category) {
        if (category == null || category.isBlank()) {
            return null;
        }
        return MemoryCategory.fromValue(category).value();
    }

    public static boolean isRowAccessibleInProject(UserMemoryEntity row, String activeProjectId) {
        if (row.getScope() != MemoryScope.PROJECT) {
            return true;
        }
        return activeProjectId != null && activeProjectId.equals(row.getProjectId());
    }

    public static String lookupProjectName(Map<String, String> projectNames, String projectId) {
        if (projectNames == null || projectId == null || projectId.isBlank()) {
            return null;
        }
        return projectNames.get(projectId);
    }

    @SuppressWarnings("null")
    private static LambdaQueryWrapper<UserMemoryEntity> buildListWrapper(
            String userId,
            String scope,
            String projectId,
            String category,
            Boolean pinned,
            String query) {
        LambdaQueryWrapper<UserMemoryEntity> wrapper = baseUserWrapper(userId, null);
        if (scope != null) {
            wrapper.eq(UserMemoryEntity::getScope, scope);
        }
        if (projectId != null) {
            wrapper.eq(UserMemoryEntity::getProjectId, projectId);
        }
        applyOptionalFilters(wrapper, category, pinned);
        if (query != null) {
            wrapper.like(UserMemoryEntity::getContent, query);
        }
        return wrapper;
    }

    @SuppressWarnings("null")
    private static LambdaQueryWrapper<UserMemoryEntity> buildDuplicateWrapper(
            String userId,
            String scope,
            String projectId,
            String normalizedContent,
            String evalTrialId) {
        LambdaQueryWrapper<UserMemoryEntity> wrapper = baseUserWrapper(userId, evalTrialId)
                .eq(UserMemoryEntity::getScope, scope)
                .eq(UserMemoryEntity::getContent, normalizedContent);
        applyProjectIdConstraint(wrapper, projectId);
        return wrapper.last("LIMIT 1");
    }

    @SuppressWarnings("null")
    private static LambdaQueryWrapper<UserMemoryEntity> buildPinnedQuotaWrapper(
            String userId, String scope, String projectId, String evalTrialId) {
        LambdaQueryWrapper<UserMemoryEntity> wrapper = baseUserWrapper(userId, evalTrialId)
                .eq(UserMemoryEntity::getScope, scope)
                .eq(UserMemoryEntity::getPinned, true);
        applyProjectIdConstraint(wrapper, projectId);
        return wrapper;
    }

    @SuppressWarnings("null")
    private static LambdaQueryWrapper<UserMemoryEntity> buildLockRowWrapper(
            String userId, String memoryId, String evalTrialId) {
        return baseUserWrapper(userId, evalTrialId)
                .eq(UserMemoryEntity::getId, memoryId)
                .last("FOR UPDATE");
    }

    @SuppressWarnings("null")
    private static LambdaQueryWrapper<UserMemoryEntity> buildScopedRowsWrapper(
            String userId, String projectId, Boolean pinned, String evalTrialId) {
        LambdaQueryWrapper<UserMemoryEntity> wrapper = baseUserWrapper(userId, evalTrialId);
        if (projectId != null) {
            applyPersonalOrProjectFilter(wrapper, projectId);
        } else {
            wrapper.eq(UserMemoryEntity::getScope, MemoryScope.PERSONAL.value());
        }
        applyOptionalFilters(wrapper, null, pinned);
        return wrapper.orderByDesc(UserMemoryEntity::getUpdatedAt).orderByDesc(UserMemoryEntity::getId);
    }

    @SuppressWarnings("null")
    private static LambdaQueryWrapper<UserMemoryEntity> buildHydrateWrapper(
            String userId,
            String projectId,
            String effectiveScope,
            String category,
            Boolean pinnedFilter,
            List<String> candidateIds) {
        LambdaQueryWrapper<UserMemoryEntity> wrapper = buildScopedQueryWrapper(
                userId, projectId, effectiveScope, category, pinnedFilter, null);
        return wrapper.in(UserMemoryEntity::getId, candidateIds);
    }

    @SuppressWarnings("null")
    private static LambdaQueryWrapper<UserMemoryEntity> buildFallbackSearchWrapper(
            String userId,
            String projectId,
            String effectiveScope,
            String category,
            Boolean pinnedFilter,
            String query,
            int limit,
            String evalTrialId) {
        LambdaQueryWrapper<UserMemoryEntity> wrapper = buildScopedQueryWrapper(
                userId, projectId, effectiveScope, category, pinnedFilter, evalTrialId);
        String trimmedQuery = query.trim();
        String[] terms = trimmedQuery.split("\\s+");
        wrapper.and(
                w -> {
                    w.like(UserMemoryEntity::getContent, trimmedQuery);
                    for (String term : terms) {
                        if (term.length() >= 2) {
                            w.or().like(UserMemoryEntity::getContent, term);
                        }
                    }
                });
        return wrapper.orderByDesc(UserMemoryEntity::getPinned)
                .orderByDesc(UserMemoryEntity::getUpdatedAt)
                .orderByDesc(UserMemoryEntity::getId)
                .last("LIMIT " + limit);
    }

    @SuppressWarnings("null")
    private static LambdaQueryWrapper<UserMemoryEntity> baseUserWrapper(
            String userId, String evalTrialId) {
        LambdaQueryWrapper<UserMemoryEntity> wrapper = new LambdaQueryWrapper<UserMemoryEntity>()
                .eq(UserMemoryEntity::getUserId, userId);
        applyTrialScope(wrapper, evalTrialId);
        return wrapper;
    }

    private static LambdaQueryWrapper<UserMemoryEntity> buildScopedQueryWrapper(
            String userId,
            String projectId,
            String effectiveScope,
            String category,
            Boolean pinnedFilter,
            String evalTrialId) {
        LambdaQueryWrapper<UserMemoryEntity> wrapper = baseUserWrapper(userId, evalTrialId);
        applyScopeFilter(wrapper, projectId, effectiveScope);
        applyOptionalFilters(wrapper, category, pinnedFilter);
        return wrapper;
    }

    @SuppressWarnings("null")
    private static void applyOptionalFilters(
            LambdaQueryWrapper<UserMemoryEntity> wrapper, String category, Boolean pinned) {
        if (category != null) {
            wrapper.eq(UserMemoryEntity::getCategory, category);
        }
        if (pinned != null) {
            wrapper.eq(UserMemoryEntity::getPinned, pinned);
        }
    }

    @SuppressWarnings("null")
    private static void applyScopeFilter(
            LambdaQueryWrapper<UserMemoryEntity> wrapper, String projectId, String effectiveScope) {
        if ("personal".equals(effectiveScope)
                || (projectId == null && !"project".equals(effectiveScope))) {
            wrapper.eq(UserMemoryEntity::getScope, MemoryScope.PERSONAL.value());
        } else if ("project".equals(effectiveScope)) {
            wrapper.eq(UserMemoryEntity::getScope, MemoryScope.PROJECT.value())
                    .eq(UserMemoryEntity::getProjectId, projectId);
        } else {
            applyPersonalOrProjectFilter(wrapper, projectId);
        }
    }

    @SuppressWarnings("null")
    private static void applyTrialScope(
            LambdaQueryWrapper<UserMemoryEntity> wrapper, String evalTrialId) {
        if (evalTrialId == null || evalTrialId.isBlank()) {
            wrapper.isNull(UserMemoryEntity::getEvalTrialId);
        } else {
            wrapper.eq(UserMemoryEntity::getEvalTrialId, evalTrialId);
        }
    }

    @SuppressWarnings("null")
    private static void applyProjectIdConstraint(
            LambdaQueryWrapper<UserMemoryEntity> wrapper, String projectId) {
        if (projectId != null) {
            wrapper.eq(UserMemoryEntity::getProjectId, projectId);
        } else {
            wrapper.isNull(UserMemoryEntity::getProjectId);
        }
    }

    @SuppressWarnings("null")
    private static void applyPersonalOrProjectFilter(
            LambdaQueryWrapper<UserMemoryEntity> wrapper, String projectId) {
        wrapper.and(
                w -> w.eq(UserMemoryEntity::getScope, MemoryScope.PERSONAL.value())
                        .or(
                                p -> p.eq(
                                        UserMemoryEntity::getScope,
                                        MemoryScope.PROJECT.value())
                                        .eq(
                                                UserMemoryEntity::getProjectId,
                                                projectId)));
    }
}
