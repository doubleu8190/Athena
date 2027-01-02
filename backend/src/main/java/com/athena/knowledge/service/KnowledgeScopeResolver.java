package com.athena.knowledge.service;

import com.athena.access.enums.VisibilityScope;
import com.athena.knowledge.entity.KnowledgeBaseEntity;
import com.athena.knowledge.mapper.KnowledgeBaseMapper;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseResponse;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 知识库检索范围解析协作者（显式范围校验与默认项目/部门/公司库合并）。
 */
final class KnowledgeScopeResolver {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeScopeResolver.class);
    private static final int SHARED_BASE_BATCH_SIZE = 100;
    private static final int MAX_SHARED_BASE_SCAN_BATCHES = 10;

    private final KnowledgeService knowledgeService;
    private final KnowledgeBaseMapper baseMapper;
    private final int maxSearchBases;

    KnowledgeScopeResolver(
            KnowledgeService knowledgeService,
            KnowledgeBaseMapper baseMapper,
            int maxSearchBases) {
        this.knowledgeService = knowledgeService;
        this.baseMapper = baseMapper;
        this.maxSearchBases = maxSearchBases;
    }

    Optional<List<String>> resolveSearchableBaseIds(
            String ownerId, @Nullable String projectId, @Nullable List<String> requestedBaseIds) {
        String owner = KnowledgeService.requireText(ownerId, "owner_id_required");
        if (requestedBaseIds != null) {
            return resolveExplicitBaseIds(owner, requestedBaseIds);
        }
        return resolveDefaultBaseIds(owner, projectId);
    }

    private Optional<List<String>> resolveExplicitBaseIds(
            String owner, List<String> requestedBaseIds) {
        if (requestedBaseIds.isEmpty()) {
            return Optional.empty();
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String id : requestedBaseIds) {
            if (id != null && !id.isBlank()) {
                normalized.add(id.trim());
            }
        }
        if (normalized.isEmpty()) {
            return Optional.empty();
        }
        List<String> deduped = List.copyOf(normalized);
        if (deduped.size() > maxSearchBases) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "knowledge_scope_unavailable");
        }
        Set<String> readable = knowledgeService.filterReadableBaseIds(owner, deduped);
        List<String> effective = deduped.stream().filter(readable::contains).toList();
        return effective.isEmpty() ? Optional.empty() : Optional.of(effective);
    }

    private Optional<List<String>> resolveDefaultBaseIds(String owner, @Nullable String projectId) {
        Set<String> ordered = new LinkedHashSet<>();
        addProjectBases(owner, projectId, ordered);
        addSharedBases(owner, ordered);
        if (ordered.isEmpty()) {
            return Optional.empty();
        }
        List<String> result = new ArrayList<>(ordered);
        if (result.size() > maxSearchBases) {
            result = result.subList(0, maxSearchBases);
        }
        return Optional.of(Collections.unmodifiableList(result));
    }

    private void addProjectBases(String owner, @Nullable String projectId, Set<String> ordered) {
        if (projectId == null || projectId.isBlank()) {
            return;
        }
        try {
            for (KnowledgeBaseResponse b : knowledgeService.listProjectBases(owner, projectId)) {
                ordered.add(b.id());
            }
        } catch (DomainException e) {
            if (e.getStatus() == HttpStatus.NOT_FOUND || e.getStatus() == HttpStatus.FORBIDDEN) {
                log.debug(
                        "knowledge_scope_skip_project_bases project_id={} status={} code={}",
                        projectId,
                        e.getStatus().value(),
                        e.getCode());
                return;
            }
            log.warn(
                    "knowledge_scope_project_bases_failed project_id={} status={} code={}",
                    projectId,
                    e.getStatus().value(),
                    e.getCode(),
                    e);
            throw e;
        }
    }

    @SuppressWarnings("null")
    private void addSharedBases(String owner, Set<String> ordered) {
        addSharedBasesByScopes(
                owner,
                List.of(VisibilityScope.DEPARTMENT.value(), VisibilityScope.RESTRICTED.value()),
                ordered);
        if (ordered.size() < maxSearchBases) {
            addSharedBasesByScopes(owner, List.of(VisibilityScope.COMPANY.value()), ordered);
        }
    }

    @SuppressWarnings("null")
    private void addSharedBasesByScopes(String owner, List<String> scopes, Set<String> ordered) {
        Instant lastUpdatedAt = null;
        String lastId = null;
        for (int batch = 0; batch < MAX_SHARED_BASE_SCAN_BATCHES; batch++) {
            if (ordered.size() >= maxSearchBases) {
                return;
            }
            LambdaQueryWrapper<KnowledgeBaseEntity> wrapper =
                    new LambdaQueryWrapper<KnowledgeBaseEntity>()
                            .isNull(KnowledgeBaseEntity::getDeletedAt)
                            .in(KnowledgeBaseEntity::getVisibilityScope, scopes);
            if (lastUpdatedAt != null && lastId != null) {
                Instant cursorTime = lastUpdatedAt;
                String cursorId = lastId;
                wrapper.and(
                        w ->
                                w.lt(KnowledgeBaseEntity::getUpdatedAt, cursorTime)
                                        .or(
                                                tie ->
                                                        tie.eq(
                                                                        KnowledgeBaseEntity::getUpdatedAt,
                                                                        cursorTime)
                                                                .gt(
                                                                        KnowledgeBaseEntity::getId,
                                                                        cursorId)));
            }
            wrapper.orderByDesc(KnowledgeBaseEntity::getUpdatedAt)
                    .orderByAsc(KnowledgeBaseEntity::getId)
                    .last("LIMIT " + SHARED_BASE_BATCH_SIZE);
            List<KnowledgeBaseEntity> candidates = baseMapper.selectList(wrapper);
            if (candidates == null || candidates.isEmpty()) {
                return;
            }
            List<KnowledgeBaseEntity> readable =
                    knowledgeService.filterReadableBases(owner, candidates);
            for (KnowledgeBaseEntity kb : readable) {
                ordered.add(kb.getId());
                if (ordered.size() >= maxSearchBases) {
                    return;
                }
            }
            if (candidates.size() < SHARED_BASE_BATCH_SIZE) {
                return;
            }
            KnowledgeBaseEntity tail = candidates.getLast();
            lastUpdatedAt = tail.getUpdatedAt();
            lastId = tail.getId();
        }
        log.warn(
                "knowledge_scope_scan_truncated scopes={} scanned_batches={} collected={}",
                scopes,
                MAX_SHARED_BASE_SCAN_BATCHES,
                ordered.size());
    }
}
