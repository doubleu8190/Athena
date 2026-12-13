package com.athena.memory.service;

import com.athena.common.Ids;
import com.athena.preference.entity.UserMemoryEntity;
import com.athena.preference.enums.MemoryCategory;
import com.athena.preference.enums.MemoryScope;
import com.athena.preference.enums.UserMemorySource;
import com.athena.preference.model.PreferenceModels.UserMemoryResponse;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.http.HttpStatus;

/**
 * 记忆 MyBatis-Plus 查询条件构造、实体映射与参数归一化辅助类。
 */
final class MemoryQuerySupport {

    private MemoryQuerySupport() {
    }

    static UserMemoryEntity buildNewEntity(
            String userId,
            MemoryScope scope,
            String projectId,
            MemoryCategory category,
            boolean pinned,
            String content,
            UserMemorySource source,
            String sourceSessionId,
            String evalTrialId,
            Instant now) {
        UserMemoryEntity entity = new UserMemoryEntity();
        entity.setId(Ids.newId("umem"));
        entity.setUserId(userId);
        entity.setScope(scope);
        entity.setProjectId(projectId);
        entity.setCategory(category);
        entity.setPinned(pinned);
        entity.setContent(content);
        entity.setSource(source);
        entity.setSourceSessionId(trimToNull(sourceSessionId));
        entity.setEvalTrialId(evalTrialId);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        return entity;
    }

    static UserMemoryResponse toMemoryResponse(UserMemoryEntity row, String projectName) {
        MemoryScope scope = row.getScope() != null ? row.getScope() : MemoryScope.PERSONAL;
        MemoryCategory category = row.getCategory() != null ? row.getCategory() : MemoryCategory.FACT;
        boolean pinned = Boolean.TRUE.equals(row.getPinned());
        return new UserMemoryResponse(
                row.getId(),
                row.getContent(),
                scope,
                row.getProjectId(),
                projectName,
                category,
                pinned,
                row.getSource(),
                row.getSourceSessionId(),
                row.getCreatedAt(),
                row.getUpdatedAt());
    }

    @SuppressWarnings("null")
    static LambdaQueryWrapper<UserMemoryEntity> buildListWrapper(
            String userId,
            String scope,
            String projectId,
            String category,
            Boolean pinned,
            String query) {
        LambdaQueryWrapper<UserMemoryEntity> wrapper = new LambdaQueryWrapper<UserMemoryEntity>()
                .eq(UserMemoryEntity::getUserId, userId);
        applyTrialScope(wrapper, null);
        if (scope != null) {
            wrapper.eq(UserMemoryEntity::getScope, scope);
        }
        if (projectId != null) {
            wrapper.eq(UserMemoryEntity::getProjectId, projectId);
        }
        if (category != null) {
            wrapper.eq(UserMemoryEntity::getCategory, category);
        }
        if (pinned != null) {
            wrapper.eq(UserMemoryEntity::getPinned, pinned);
        }
        if (query != null) {
            wrapper.like(UserMemoryEntity::getContent, query);
        }
        return wrapper;
    }

    @SuppressWarnings("null")
    static LambdaQueryWrapper<UserMemoryEntity> buildDuplicateWrapper(
            String userId,
            String scope,
            String projectId,
            String normalizedContent,
            String evalTrialId) {
        LambdaQueryWrapper<UserMemoryEntity> wrapper = new LambdaQueryWrapper<UserMemoryEntity>()
                .eq(UserMemoryEntity::getUserId, userId)
                .eq(UserMemoryEntity::getScope, scope)
                .eq(UserMemoryEntity::getContent, normalizedContent);
        applyTrialScope(wrapper, evalTrialId);
        applyProjectIdConstraint(wrapper, projectId);
        wrapper.last("LIMIT 1");
        return wrapper;
    }

    @SuppressWarnings("null")
    static LambdaQueryWrapper<UserMemoryEntity> buildPinnedQuotaWrapper(
            String userId, String scope, String projectId, String evalTrialId) {
        LambdaQueryWrapper<UserMemoryEntity> wrapper = new LambdaQueryWrapper<UserMemoryEntity>()
                .eq(UserMemoryEntity::getUserId, userId)
                .eq(UserMemoryEntity::getScope, scope)
                .eq(UserMemoryEntity::getPinned, true);
        applyTrialScope(wrapper, evalTrialId);
        applyProjectIdConstraint(wrapper, projectId);
        return wrapper;
    }

    @SuppressWarnings("null")
    static LambdaQueryWrapper<UserMemoryEntity> buildLockRowWrapper(
            String userId, String memoryId, String evalTrialId) {
        LambdaQueryWrapper<UserMemoryEntity> wrapper = new LambdaQueryWrapper<UserMemoryEntity>()
                .eq(UserMemoryEntity::getId, memoryId)
                .eq(UserMemoryEntity::getUserId, userId);
        applyTrialScope(wrapper, evalTrialId);
        wrapper.last("FOR UPDATE");
        return wrapper;
    }

    @SuppressWarnings("null")
    static LambdaQueryWrapper<UserMemoryEntity> buildScopedRowsWrapper(
            String userId, String projectId, Boolean pinned, String evalTrialId) {
        LambdaQueryWrapper<UserMemoryEntity> wrapper = new LambdaQueryWrapper<UserMemoryEntity>()
                .eq(UserMemoryEntity::getUserId, userId);
        applyTrialScope(wrapper, evalTrialId);
        if (projectId != null) {
            applyPersonalOrProjectFilter(wrapper, projectId);
        } else {
            wrapper.eq(UserMemoryEntity::getScope, MemoryScope.PERSONAL.value());
        }
        if (pinned != null) {
            wrapper.eq(UserMemoryEntity::getPinned, pinned);
        }
        wrapper.orderByDesc(UserMemoryEntity::getUpdatedAt).orderByDesc(UserMemoryEntity::getId);
        return wrapper;
    }

    @SuppressWarnings("null")
    static LambdaQueryWrapper<UserMemoryEntity> buildHydrateWrapper(
            String userId,
            String projectId,
            String effectiveScope,
            String category,
            Boolean pinnedFilter,
            List<String> candidateIds) {
        LambdaQueryWrapper<UserMemoryEntity> wrapper = new LambdaQueryWrapper<UserMemoryEntity>()
                .eq(UserMemoryEntity::getUserId, userId)
                .in(UserMemoryEntity::getId, candidateIds);
        applyTrialScope(wrapper, null);
        applyScopeFilter(wrapper, projectId, effectiveScope);
        if (category != null) {
            wrapper.eq(UserMemoryEntity::getCategory, category);
        }
        if (pinnedFilter != null) {
            wrapper.eq(UserMemoryEntity::getPinned, pinnedFilter);
        }
        return wrapper;
    }

    @SuppressWarnings("null")
    static LambdaQueryWrapper<UserMemoryEntity> buildFallbackSearchWrapper(
            String userId,
            String projectId,
            String effectiveScope,
            String category,
            Boolean pinnedFilter,
            String query,
            int limit,
            String evalTrialId) {
        LambdaQueryWrapper<UserMemoryEntity> wrapper = new LambdaQueryWrapper<UserMemoryEntity>()
                .eq(UserMemoryEntity::getUserId, userId);
        applyTrialScope(wrapper, evalTrialId);
        applyScopeFilter(wrapper, projectId, effectiveScope);
        if (category != null) {
            wrapper.eq(UserMemoryEntity::getCategory, category);
        }
        if (pinnedFilter != null) {
            wrapper.eq(UserMemoryEntity::getPinned, pinnedFilter);
        }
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
        wrapper.orderByDesc(UserMemoryEntity::getPinned)
                .orderByDesc(UserMemoryEntity::getUpdatedAt)
                .orderByDesc(UserMemoryEntity::getId)
                .last("LIMIT " + limit);
        return wrapper;
    }

    @SuppressWarnings("null")
    static void applyScopeFilter(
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
    static void applyTrialScope(
            LambdaQueryWrapper<UserMemoryEntity> wrapper, String evalTrialId) {
        if (evalTrialId == null || evalTrialId.isBlank()) {
            wrapper.isNull(UserMemoryEntity::getEvalTrialId);
        } else {
            wrapper.eq(UserMemoryEntity::getEvalTrialId, evalTrialId);
        }
    }

    static String normalizeOptionalScopeFilter(String raw) {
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

    static String normalizeOptionalCategory(String category) {
        if (category == null || category.isBlank()) {
            return null;
        }
        return MemoryCategory.fromValue(category).value();
    }

    static boolean isRowAccessibleInProject(UserMemoryEntity row, String activeProjectId) {
        if (row.getScope() != MemoryScope.PROJECT) {
            return true;
        }
        return activeProjectId != null && activeProjectId.equals(row.getProjectId());
    }

    static String lookupProjectName(Map<String, String> projectNames, String projectId) {
        if (projectNames == null || projectId == null || projectId.isBlank()) {
            return null;
        }
        return projectNames.get(projectId);
    }

    static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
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
