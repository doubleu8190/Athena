package com.athena.memory.service;

import com.athena.common.CommonUtils;
import com.athena.common.Ids;
import com.athena.common.store.GraphStore;
import com.athena.memory.enums.SaveMemoryStatus;
import com.athena.memory.model.MemoryModels;
import com.athena.memory.model.MemoryModels.SaveMemoryOutcome;
import com.athena.memory.model.MemoryModels.SearchMemoriesOutcome;
import com.athena.org.mapper.UserMapper;
import com.athena.preference.entity.UserMemoryEntity;
import com.athena.preference.enums.MemoryCategory;
import com.athena.preference.enums.MemoryScope;
import com.athena.preference.enums.UserMemorySource;
import com.athena.preference.mapper.UserMemoryMapper;
import com.athena.preference.mapper.UserWorkProfileMapper;
import com.athena.preference.model.PreferenceModels;
import com.athena.preference.model.PreferenceModels.UserMemoryListResponse;
import com.athena.preference.model.PreferenceModels.UserMemoryResponse;
import com.athena.project.entity.ProjectEntity;
import com.athena.project.event.ProjectDeletedEvent;
import com.athena.project.mapper.ProjectMapper;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 长期记忆核心应用服务：负责个人/项目记忆 CRUD、精确去重、常驻与按需混合检索及上下文组装。
 */
@Service
public class MemoryService {

    private final MemoryRepository memoryRepository;
    private final MemoryGraphStoreSync graphStoreSync;
    private final MemoryRetrievalService retrievalService;
    private final MemoryPromptRenderer promptRenderer;
    private final MemoryIndexService memoryIndexService;
    private final Clock clock;

    private record ResolvedProjectRef(String projectId, String projectName) {
    }

    @Autowired
    public MemoryService(
            MemoryRepository memoryRepository,
            MemoryGraphStoreSync graphStoreSync,
            MemoryRetrievalService retrievalService,
            MemoryPromptRenderer promptRenderer,
            MemoryIndexService memoryIndexService,
            Clock clock) {
        this.memoryRepository = memoryRepository;
        this.graphStoreSync = graphStoreSync;
        this.retrievalService = retrievalService;
        this.promptRenderer = promptRenderer;
        this.memoryIndexService = memoryIndexService;
        this.clock = clock;
    }

    // 兼容既有测试直接构造器，避免大面积修改测试装配代码
    public MemoryService(
            UserMemoryMapper memoryMapper,
            UserWorkProfileMapper profileMapper,
            UserMapper userMapper,
            ProjectMapper projectMapper,
            MemoryIndexService memoryIndexService,
            Clock clock,
            GraphStore graphStore) {
        this(
                new MemoryRepository(memoryMapper, profileMapper, userMapper, projectMapper),
                new MemoryGraphStoreSync(
                        graphStore,
                        new MemoryRepository(memoryMapper, profileMapper, userMapper, projectMapper)),
                new MemoryRetrievalService(
                        new MemoryRepository(memoryMapper, profileMapper, userMapper, projectMapper),
                        new MemoryGraphStoreSync(
                                graphStore,
                                new MemoryRepository(memoryMapper, profileMapper, userMapper, projectMapper)),
                        memoryIndexService),
                new MemoryPromptRenderer(),
                memoryIndexService,
                clock);
    }

    public boolean isMemoryEnabled(String userId) {
        return memoryRepository.isMemoryEnabled(userId);
    }

    public UserMemoryListResponse listMemories(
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
        String normalizedScope = MemoryRepository.normalizeOptionalScopeFilter(scope);
        String normalizedProjectId = CommonUtils.trimToNull(projectId);
        String normalizedCategory = MemoryRepository.normalizeOptionalCategory(category);
        String normalizedQuery = CommonUtils.trimToNull(query);

        Page<UserMemoryEntity> resultPage = memoryRepository.selectPage(
                userId, normalizedScope, normalizedProjectId, normalizedCategory, pinned, normalizedQuery, page,
                pageSize);
        List<UserMemoryEntity> rows = resultPage != null && resultPage.getRecords() != null
                ? resultPage.getRecords()
                : List.of();
        int total = resultPage != null ? (int) resultPage.getTotal() : rows.size();
        int pinnedCount = memoryRepository.countPinned(
                userId, normalizedScope, normalizedProjectId, normalizedCategory, normalizedQuery);

        Map<String, String> projectNames = memoryRepository.resolveProjectNames(userId, rows);
        List<UserMemoryResponse> items = rows.stream()
                .map(
                        row -> toMemoryResponse(
                                row, MemoryRepository.lookupProjectName(projectNames, row.getProjectId())))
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

    @Transactional(rollbackFor = Exception.class)
    public SaveMemoryOutcome saveMemory(
            String userId,
            String content,
            String scope,
            String projectId,
            String category,
            Boolean pinned,
            UserMemorySource source,
            String sourceSessionId,
            String evalTrialId) {
        String effectiveTrialId = CommonUtils.trimToNull(evalTrialId);
        String normalizedContent = PreferenceModels.validateUserMemoryContent(content);
        MemoryScope effectiveScope = MemoryScope.fromValue(scope);
        MemoryCategory effectiveCategory = MemoryCategory.fromValue(category);
        boolean effectivePinned = Boolean.TRUE.equals(pinned);
        UserMemorySource effectiveSource = source != null ? source : UserMemorySource.MANUAL;

        ResolvedProjectRef projectRef = resolveProjectForSave(userId, effectiveScope, projectId);
        memoryRepository.lockUserForMemoryWrite(userId);
        ensureChatMemoryEnabled(userId, effectiveSource, effectiveTrialId);

        UserMemoryEntity duplicate = memoryRepository.findDuplicate(
                userId, effectiveScope.value(), projectRef.projectId(), normalizedContent, effectiveTrialId);
        if (duplicate != null) {
            return new SaveMemoryOutcome(
                    SaveMemoryStatus.UNCHANGED,
                    toMemoryResponse(duplicate, projectRef.projectName()));
        }

        memoryRepository.ensureTotalQuota(userId, effectiveTrialId);
        if (effectivePinned) {
            memoryRepository.ensurePinnedQuota(
                    userId, effectiveScope.value(), projectRef.projectId(), effectiveTrialId);
        }

        UserMemoryEntity entity = buildNewEntity(
                userId,
                effectiveScope,
                projectRef.projectId(),
                effectiveCategory,
                effectivePinned,
                normalizedContent,
                effectiveSource,
                sourceSessionId,
                effectiveTrialId,
                clock.instant());
        memoryRepository.insert(entity);

        if (effectiveTrialId == null) {
            graphStoreSync.syncMemory(entity);
            CommonUtils.runAfterCommit(() -> memoryIndexService.indexMemoryAsync(entity));
        }

        return new SaveMemoryOutcome(
                SaveMemoryStatus.CREATED, toMemoryResponse(entity, projectRef.projectName()));
    }

    @Transactional(rollbackFor = Exception.class)
    public UserMemoryResponse updateMemory(
            String userId, String memoryId, String content, String category, Boolean pinned) {
        return updateMemoryInternal(userId, null, false, null, memoryId, content, category, pinned);
    }

    @Transactional(rollbackFor = Exception.class)
    public UserMemoryResponse updateMemoryInContext(
            String userId,
            String activeProjectId,
            String evalTrialId,
            String memoryId,
            String content,
            String category,
            Boolean pinned) {
        return updateMemoryInternal(
                userId,
                CommonUtils.trimToNull(activeProjectId),
                true,
                CommonUtils.trimToNull(evalTrialId),
                memoryId,
                content,
                category,
                pinned);
    }

    @Transactional(rollbackFor = Exception.class)
    public void deleteMemory(String userId, String memoryId) {
        deleteMemoryInternal(userId, null, false, null, memoryId);
    }

    @Transactional(rollbackFor = Exception.class)
    public void deleteMemoryInContext(
            String userId, String activeProjectId, String evalTrialId, String memoryId) {
        deleteMemoryInternal(
                userId,
                CommonUtils.trimToNull(activeProjectId),
                true,
                CommonUtils.trimToNull(evalTrialId),
                memoryId);
    }

    @EventListener
    public void onProjectDeleted(ProjectDeletedEvent event) {
        if (event == null) {
            return;
        }
        deleteProjectMemories(event.ownerId(), event.projectId());
    }

    @Transactional(rollbackFor = Exception.class)
    public void deleteProjectMemories(String userId, String projectId) {
        if (userId == null || userId.isBlank() || projectId == null || projectId.isBlank()) {
            return;
        }
        memoryRepository.deleteProjectMemories(userId, projectId);
        graphStoreSync.deleteProjectMemories(userId, projectId);
        CommonUtils.runAfterCommit(() -> memoryIndexService.deleteProjectMemoriesAsync(userId, projectId));
    }

    public SearchMemoriesOutcome searchMemories(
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
        return retrievalService.search(
                userId,
                projectId,
                query,
                scopeFilter,
                category,
                pinnedFilter,
                limit,
                timeoutMs,
                enforceMemoryEnabled,
                evalTrialId);
    }

    public record MemoryPromptSections(String pinnedSection, String recalledSection) {

        public static MemoryPromptSections empty() {
            return new MemoryPromptSections(null, null);
        }

        public String combined() {
            boolean hasPinned = pinnedSection != null && !pinnedSection.isBlank();
            boolean hasRecalled = recalledSection != null && !recalledSection.isBlank();
            if (!hasPinned && !hasRecalled) {
                return null;
            }
            if (!hasPinned) {
                return recalledSection;
            }
            if (!hasRecalled) {
                return pinnedSection;
            }
            return pinnedSection + "\n\n" + recalledSection;
        }
    }

    public String buildMemoryPromptContext(
            String userId, String projectId, String userQueryText, String evalTrialId) {
        return buildMemoryPromptSections(userId, projectId, userQueryText, evalTrialId).combined();
    }

    public MemoryPromptSections buildMemoryPromptSections(
            String userId, String projectId, String userQueryText, String evalTrialId) {
        String effectiveTrialId = CommonUtils.trimToNull(evalTrialId);
        if (userId == null
                || userId.isBlank()
                || (effectiveTrialId == null && !memoryRepository.isMemoryEnabled(userId))) {
            return MemoryPromptSections.empty();
        }
        String activeProjectId = CommonUtils.trimToNull(projectId);
        List<UserMemoryEntity> pinnedRows = memoryRepository.findScopedRows(
                userId, activeProjectId, true, effectiveTrialId);
        Map<String, String> projectNames = memoryRepository.resolveProjectNames(userId, pinnedRows);

        return promptRenderer.render(
                pinnedRows,
                projectNames,
                () -> {
                    if (userQueryText == null || userQueryText.isBlank()) {
                        return List.of();
                    }
                    return retrievalService.search(
                            userId,
                            activeProjectId,
                            userQueryText,
                            "all",
                            null,
                            false,
                            MemoryModels.AUTO_RECALL_MAX_ITEMS + 4,
                            MemoryModels.AUTO_RECALL_TIMEOUT_MS,
                            false,
                            effectiveTrialId).items();
                });
    }

    public static UserMemoryResponse toMemoryResponse(UserMemoryEntity row, String projectName) {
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

    private UserMemoryResponse updateMemoryInternal(
            String userId,
            String activeProjectId,
            boolean enforceProjectScope,
            String evalTrialId,
            String memoryId,
            String content,
            String category,
            Boolean pinned) {
        if (content == null && category == null && pinned == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "memory_update_empty");
        }
        String normalizedContent = content != null ? PreferenceModels.validateUserMemoryContent(content) : null;
        MemoryCategory normalizedCategory = category != null ? MemoryCategory.fromValue(category) : null;

        UserMemoryEntity row = memoryRepository.lockAccessibleMemory(
                userId, activeProjectId, enforceProjectScope, evalTrialId, memoryId);
        if (Boolean.TRUE.equals(pinned) && !Boolean.TRUE.equals(row.getPinned())) {
            MemoryScope rowScope = row.getScope() != null ? row.getScope() : MemoryScope.PERSONAL;
            memoryRepository.ensurePinnedQuota(userId, rowScope.value(), row.getProjectId(), evalTrialId);
        }

        if (normalizedContent != null && !normalizedContent.equals(row.getContent())) {
            row.setContent(normalizedContent);
            row.setUpdatedAt(clock.instant());
        }
        if (normalizedCategory != null) {
            row.setCategory(normalizedCategory);
        }
        if (pinned != null) {
            row.setPinned(pinned);
        }
        memoryRepository.updateById(row);

        if (evalTrialId == null) {
            graphStoreSync.syncMemory(row);
            CommonUtils.runAfterCommit(() -> memoryIndexService.indexMemoryAsync(row));
        }

        return toMemoryResponse(row, memoryRepository.resolveProjectName(userId, row.getProjectId()));
    }

    private void deleteMemoryInternal(
            String userId,
            String activeProjectId,
            boolean enforceProjectScope,
            String evalTrialId,
            String memoryId) {
        UserMemoryEntity row = memoryRepository.lockAccessibleMemory(
                userId, activeProjectId, enforceProjectScope, evalTrialId, memoryId);
        memoryRepository.deleteById(row.getId());
        if (evalTrialId == null) {
            graphStoreSync.deleteMemory(row);
            String deletedId = row.getId();
            CommonUtils.runAfterCommit(() -> memoryIndexService.deleteMemoryAsync(deletedId));
        }
    }

    private ResolvedProjectRef resolveProjectForSave(
            String userId, MemoryScope effectiveScope, String projectId) {
        if (effectiveScope != MemoryScope.PROJECT) {
            return new ResolvedProjectRef(null, null);
        }
        String effectiveProjectId = CommonUtils.trimToNull(projectId);
        if (effectiveProjectId == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "memory_project_required");
        }
        ProjectEntity project = memoryRepository.findActiveProject(userId, effectiveProjectId);
        if (project == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "project_not_found");
        }
        return new ResolvedProjectRef(effectiveProjectId, project.getName());
    }

    private void ensureChatMemoryEnabled(
            String userId, UserMemorySource source, String evalTrialId) {
        boolean isChatSource = source == UserMemorySource.CHAT_EXPLICIT || source == UserMemorySource.CHAT_AUTO;
        if (evalTrialId == null && isChatSource && !memoryRepository.isMemoryEnabled(userId)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "user_memory_disabled");
        }
    }

    private static UserMemoryEntity buildNewEntity(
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
        entity.setSourceSessionId(CommonUtils.trimToNull(sourceSessionId));
        entity.setEvalTrialId(evalTrialId);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        return entity;
    }
}
