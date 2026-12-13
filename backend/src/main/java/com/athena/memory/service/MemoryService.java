package com.athena.memory.service;

import com.athena.common.PromptBoundarySanitizer;
import com.athena.memory.enums.SaveMemoryStatus;
import com.athena.memory.model.MemoryModels;
import com.athena.memory.model.MemoryModels.SaveMemoryOutcome;
import com.athena.memory.model.MemoryModels.SearchMemoriesOutcome;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.preference.entity.UserMemoryEntity;
import com.athena.preference.entity.UserWorkProfileEntity;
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
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.time.Clock;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 长期记忆核心应用服务：负责个人/项目记忆 CRUD、精确去重、常驻与按需混合检索及上下文组装。
 */
@Service
public class MemoryService {

    private final UserMemoryMapper memoryMapper;
    private final UserWorkProfileMapper profileMapper;
    private final UserMapper userMapper;
    private final MemoryIndexService memoryIndexService;
    private final MemorySearchSupport searchSupport;
    private final Clock clock;

    private record ResolvedProjectRef(String projectId, String projectName) {
    }

    public MemoryService(
            UserMemoryMapper memoryMapper,
            UserWorkProfileMapper profileMapper,
            UserMapper userMapper,
            ProjectMapper projectMapper,
            MemoryIndexService memoryIndexService,
            Clock clock) {
        this.memoryMapper = memoryMapper;
        this.profileMapper = profileMapper;
        this.userMapper = userMapper;
        this.memoryIndexService = memoryIndexService;
        this.searchSupport = new MemorySearchSupport(memoryMapper, projectMapper, memoryIndexService);
        this.clock = clock;
    }

    public boolean isMemoryEnabled(String userId) {
        UserWorkProfileEntity profile = profileMapper.selectById(userId);
        return profile == null || Boolean.TRUE.equals(profile.getMemoryEnabled());
    }

    /**
     * 分页与多维筛选查询当前用户的记忆列表。
     */
    public UserMemoryListResponse listMemories(
            String userId,
            String scope,
            String projectId,
            String category,
            Boolean pinned,
            String query,
            int page,
            int pageSize) {
        return searchSupport.listMemories(
                userId, scope, projectId, category, pinned, query, page, pageSize);
    }

    /**
     * 新增一条记忆（同作用域精确文本去重；重复时返回 UNCHANGED）。
     */
    @Transactional(rollbackFor = Exception.class)
    public SaveMemoryOutcome saveMemory(
            String userId,
            String content,
            String scope,
            String projectId,
            String category,
            Boolean pinned,
            UserMemorySource source,
            String sourceSessionId) {
        return saveMemory(
                userId, content, scope, projectId, category, pinned, source, sourceSessionId, null);
    }

    /**
     * 新增一条记忆（支持按 evalTrialId 进行评测隔离；评测记忆不写入 Qdrant 索引）。
     */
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
        String effectiveTrialId = MemoryQuerySupport.trimToNull(evalTrialId);
        String normalizedContent = PreferenceModels.validateUserMemoryContent(content);
        MemoryScope effectiveScope = MemoryScope.fromValue(scope);
        MemoryCategory effectiveCategory = MemoryCategory.fromValue(category);
        boolean effectivePinned = Boolean.TRUE.equals(pinned);
        UserMemorySource effectiveSource = source != null ? source : UserMemorySource.MANUAL;

        ResolvedProjectRef projectRef = resolveProjectForSave(userId, effectiveScope, projectId);
        lockUserForMemoryWrite(userId);
        ensureChatMemoryEnabled(userId, effectiveSource, effectiveTrialId);

        UserMemoryEntity duplicate = memoryMapper.selectOne(
                MemoryQuerySupport.buildDuplicateWrapper(
                        userId,
                        effectiveScope.value(),
                        projectRef.projectId(),
                        normalizedContent,
                        effectiveTrialId));
        if (duplicate != null) {
            return new SaveMemoryOutcome(
                    SaveMemoryStatus.UNCHANGED,
                    toMemoryResponse(duplicate, projectRef.projectName()));
        }

        ensureTotalQuota(userId, effectiveTrialId);
        if (effectivePinned) {
            ensurePinnedQuota(
                    userId, effectiveScope.value(), projectRef.projectId(), effectiveTrialId);
        }

        UserMemoryEntity entity = MemoryQuerySupport.buildNewEntity(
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
        memoryMapper.insert(entity);

        if (effectiveTrialId == null) {
            runAfterCommit(() -> memoryIndexService.indexMemoryAsync(entity));
        }

        return new SaveMemoryOutcome(
                SaveMemoryStatus.CREATED, toMemoryResponse(entity, projectRef.projectName()));
    }

    /**
     * 更新记忆正文、分类或常驻状态（管理页接口，可跨项目）。
     */
    @Transactional(rollbackFor = Exception.class)
    public UserMemoryResponse updateMemory(
            String userId, String memoryId, String content, String category, Boolean pinned) {
        return updateMemoryInternal(userId, null, false, null, memoryId, content, category, pinned);
    }

    /**
     * 在对话上下文中更新记忆：严格校验项目边界，个人记忆全局可改，项目记忆仅允许所属项目会话修改。
     */
    @Transactional(rollbackFor = Exception.class)
    public UserMemoryResponse updateMemoryInContext(
            String userId,
            String activeProjectId,
            String memoryId,
            String content,
            String category,
            Boolean pinned) {
        return updateMemoryInContext(
                userId, activeProjectId, null, memoryId, content, category, pinned);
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
                MemoryQuerySupport.trimToNull(activeProjectId),
                true,
                MemoryQuerySupport.trimToNull(evalTrialId),
                memoryId,
                content,
                category,
                pinned);
    }

    /**
     * 删除一条记忆并异步清理 Qdrant 向量（管理页接口，可跨项目）。
     */
    @Transactional(rollbackFor = Exception.class)
    public void deleteMemory(String userId, String memoryId) {
        deleteMemoryInternal(userId, null, false, null, memoryId);
    }

    /**
     * 在对话上下文中删除记忆：严格校验项目边界，禁止跨项目或无项目会话删除项目记忆。
     */
    @Transactional(rollbackFor = Exception.class)
    public void deleteMemoryInContext(String userId, String activeProjectId, String memoryId) {
        deleteMemoryInContext(userId, activeProjectId, null, memoryId);
    }

    @Transactional(rollbackFor = Exception.class)
    public void deleteMemoryInContext(
            String userId, String activeProjectId, String evalTrialId, String memoryId) {
        deleteMemoryInternal(
                userId,
                MemoryQuerySupport.trimToNull(activeProjectId),
                true,
                MemoryQuerySupport.trimToNull(evalTrialId),
                memoryId);
    }

    /**
     * 监听项目软删除领域事件，在同一事务内清理项目记忆并在提交后异步清理 Qdrant 向量。
     */
    @EventListener
    public void onProjectDeleted(ProjectDeletedEvent event) {
        if (event == null) {
            return;
        }
        deleteProjectMemories(event.ownerId(), event.projectId());
    }

    /**
     * 随项目删除一并清理该项目下的全部项目记忆及 Qdrant 向量（不影响个人全局记忆）。
     */
    @SuppressWarnings("null")
    @Transactional(rollbackFor = Exception.class)
    public void deleteProjectMemories(String userId, String projectId) {
        if (userId == null || userId.isBlank() || projectId == null || projectId.isBlank()) {
            return;
        }
        memoryMapper.delete(
                new LambdaQueryWrapper<UserMemoryEntity>()
                        .eq(UserMemoryEntity::getUserId, userId)
                        .eq(UserMemoryEntity::getScope, MemoryScope.PROJECT.value())
                        .eq(UserMemoryEntity::getProjectId, projectId));
        runAfterCommit(() -> memoryIndexService.deleteProjectMemoriesAsync(userId, projectId));
    }

    /**
     * 混合检索记忆（Qdrant 向量 + BM25 优先，异常或超时自动降级到 Postgres 关键词检索）。
     */
    public SearchMemoriesOutcome searchMemories(
            String userId,
            String projectId,
            String query,
            String scopeFilter,
            String category,
            Boolean pinnedFilter,
            int limit,
            long timeoutMs,
            boolean enforceMemoryEnabled) {
        return searchMemories(
                userId,
                projectId,
                query,
                scopeFilter,
                category,
                pinnedFilter,
                limit,
                timeoutMs,
                enforceMemoryEnabled,
                null);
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
        String effectiveTrialId = MemoryQuerySupport.trimToNull(evalTrialId);
        if (effectiveTrialId == null && enforceMemoryEnabled && !isMemoryEnabled(userId)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "user_memory_disabled");
        }
        return searchSupport.searchMemories(
                userId,
                projectId,
                query,
                scopeFilter,
                category,
                pinnedFilter,
                limit,
                timeoutMs,
                effectiveTrialId);
    }

    /**
     * 拆分常驻记忆与本轮动态召回记忆，支持 KV Prompt Cache 前缀稳定化。
     */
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

    /**
     * 为主 Run 组装常驻记忆（<user_pinned_memories>）与按需自动召回记忆（<user_recalled_memories>）。
     */
    public String buildMemoryPromptContext(String userId, String projectId, String userQueryText) {
        return buildMemoryPromptContext(userId, projectId, userQueryText, null);
    }

    public String buildMemoryPromptContext(
            String userId, String projectId, String userQueryText, String evalTrialId) {
        return buildMemoryPromptSections(userId, projectId, userQueryText, evalTrialId).combined();
    }

    public MemoryPromptSections buildMemoryPromptSections(
            String userId, String projectId, String userQueryText, String evalTrialId) {
        String effectiveTrialId = MemoryQuerySupport.trimToNull(evalTrialId);
        if (userId == null
                || userId.isBlank()
                || (effectiveTrialId == null && !isMemoryEnabled(userId))) {
            return MemoryPromptSections.empty();
        }
        String activeProjectId = MemoryQuerySupport.trimToNull(projectId);

        List<UserMemoryEntity> pinnedRows = memoryMapper.selectList(
                MemoryQuerySupport.buildScopedRowsWrapper(
                        userId, activeProjectId, true, effectiveTrialId));
        Map<String, String> projectNames = searchSupport.resolveProjectNames(userId, pinnedRows);
        Set<String> injectedIds = new HashSet<>();
        List<String> pinnedLines = MemoryPromptBuilder.buildPinnedLines(pinnedRows, projectNames, injectedIds);

        List<String> recalledLines = buildRecalledLinesIfQueried(
                userId, activeProjectId, userQueryText, effectiveTrialId, injectedIds);

        return new MemoryPromptSections(
                MemoryPromptBuilder.wrapSection(
                        PromptBoundarySanitizer.USER_PINNED_MEMORIES_TAG, pinnedLines),
                MemoryPromptBuilder.wrapSection(
                        PromptBoundarySanitizer.USER_RECALLED_MEMORIES_TAG, recalledLines));
    }

    static int estimateTokens(String text) {
        return MemoryPromptBuilder.estimateTokens(text);
    }

    public static UserMemoryResponse toMemoryResponse(UserMemoryEntity row, String projectName) {
        return MemoryQuerySupport.toMemoryResponse(row, projectName);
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

        UserMemoryEntity row = lockAccessibleMemory(userId, activeProjectId, enforceProjectScope, evalTrialId,
                memoryId);
        if (Boolean.TRUE.equals(pinned) && !Boolean.TRUE.equals(row.getPinned())) {
            MemoryScope rowScope = row.getScope() != null ? row.getScope() : MemoryScope.PERSONAL;
            ensurePinnedQuota(userId, rowScope.value(), row.getProjectId(), evalTrialId);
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
        memoryMapper.updateById(row);

        if (evalTrialId == null) {
            runAfterCommit(() -> memoryIndexService.indexMemoryAsync(row));
        }

        return toMemoryResponse(row, searchSupport.resolveProjectName(userId, row.getProjectId()));
    }

    private void deleteMemoryInternal(
            String userId,
            String activeProjectId,
            boolean enforceProjectScope,
            String evalTrialId,
            String memoryId) {
        UserMemoryEntity row = lockAccessibleMemory(userId, activeProjectId, enforceProjectScope, evalTrialId,
                memoryId);
        memoryMapper.deleteById(row.getId());
        if (evalTrialId == null) {
            String deletedId = row.getId();
            runAfterCommit(() -> memoryIndexService.deleteMemoryAsync(deletedId));
        }
    }

    private UserMemoryEntity lockAccessibleMemory(
            String userId,
            String activeProjectId,
            boolean enforceProjectScope,
            String evalTrialId,
            String memoryId) {
        UserMemoryEntity row = memoryMapper.selectOne(
                MemoryQuerySupport.buildLockRowWrapper(userId, memoryId, evalTrialId));
        if (row == null
                || (enforceProjectScope
                        && !MemoryQuerySupport.isRowAccessibleInProject(row, activeProjectId))) {
            throw new DomainException(HttpStatus.NOT_FOUND, "user_memory_not_found");
        }
        return row;
    }

    private ResolvedProjectRef resolveProjectForSave(
            String userId, MemoryScope effectiveScope, String projectId) {
        if (effectiveScope != MemoryScope.PROJECT) {
            return new ResolvedProjectRef(null, null);
        }
        String effectiveProjectId = MemoryQuerySupport.trimToNull(projectId);
        if (effectiveProjectId == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "memory_project_required");
        }
        ProjectEntity project = searchSupport.findActiveProject(userId, effectiveProjectId);
        if (project == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "project_not_found");
        }
        return new ResolvedProjectRef(effectiveProjectId, project.getName());
    }

    private void lockUserForMemoryWrite(String userId) {
        // 锁定用户行，串行化同一用户的配额校验与精确去重写入
        UserEntity lockedUser = userMapper.selectByIdForUpdate(userId);
        if (lockedUser == null) {
            throw new DomainException(HttpStatus.UNAUTHORIZED, "user_not_found");
        }
    }

    private void ensureChatMemoryEnabled(
            String userId, UserMemorySource source, String evalTrialId) {
        boolean isChatSource = source == UserMemorySource.CHAT_EXPLICIT || source == UserMemorySource.CHAT_AUTO;
        if (evalTrialId == null && isChatSource && !isMemoryEnabled(userId)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "user_memory_disabled");
        }
    }

    @SuppressWarnings("null")
    private void ensureTotalQuota(String userId, String evalTrialId) {
        LambdaQueryWrapper<UserMemoryEntity> totalWrapper = new LambdaQueryWrapper<UserMemoryEntity>()
                .eq(UserMemoryEntity::getUserId, userId);
        MemoryQuerySupport.applyTrialScope(totalWrapper, evalTrialId);
        Long totalCount = memoryMapper.selectCount(totalWrapper);
        if (totalCount != null && totalCount >= MemoryModels.MAX_MEMORIES_PER_USER) {
            throw new DomainException(HttpStatus.CONFLICT, "user_memory_limit_reached");
        }
    }

    private void ensurePinnedQuota(
            String userId, String scope, String projectId, String evalTrialId) {
        Long pinnedCount = memoryMapper.selectCount(
                MemoryQuerySupport.buildPinnedQuotaWrapper(
                        userId, scope, projectId, evalTrialId));
        if (pinnedCount != null && pinnedCount >= MemoryModels.MAX_PINNED_PER_SCOPE) {
            throw new DomainException(HttpStatus.CONFLICT, "memory_pinned_limit_reached");
        }
    }

    private List<String> buildRecalledLinesIfQueried(
            String userId,
            String activeProjectId,
            String userQueryText,
            String effectiveTrialId,
            Set<String> injectedIds) {
        if (userQueryText == null || userQueryText.isBlank()) {
            return List.of();
        }
        SearchMemoriesOutcome outcome = searchMemories(
                userId,
                activeProjectId,
                userQueryText,
                "all",
                null,
                false,
                MemoryModels.AUTO_RECALL_MAX_ITEMS + 4,
                MemoryModels.AUTO_RECALL_TIMEOUT_MS,
                false,
                effectiveTrialId);
        return MemoryPromptBuilder.buildRecalledLines(outcome.items(), injectedIds);
    }

    private static void runAfterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            action.run();
                        }
                    });
        } else {
            action.run();
        }
    }
}
