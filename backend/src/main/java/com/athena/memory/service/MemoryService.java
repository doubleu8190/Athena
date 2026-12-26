package com.athena.memory.service;

import com.athena.common.CommonUtils;
import com.athena.common.Ids;
import com.athena.common.PromptBoundarySanitizer;
import com.athena.graph.store.GraphStore;
import com.athena.graph.store.StoreAccessContext;
import com.athena.memory.enums.SaveMemoryStatus;
import com.athena.memory.model.MemoryModels;
import com.athena.memory.model.MemoryModels.SaveMemoryOutcome;
import com.athena.memory.model.MemoryModels.SearchMemoriesOutcome;
import com.athena.memory.service.MemoryIndexService.SearchCandidatesResult;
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
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 长期记忆核心应用服务：负责个人/项目记忆 CRUD、精确去重、常驻与按需混合检索及上下文组装。
 */
@Service
public class MemoryService {

    private static final DateTimeFormatter PROMPT_DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.of("Asia/Shanghai"));

    private final UserMemoryMapper memoryMapper;
    private final UserWorkProfileMapper profileMapper;
    private final UserMapper userMapper;
    private final ProjectMapper projectMapper;
    private final MemoryIndexService memoryIndexService;
    private final GraphStore graphStore;
    private final Clock clock;

    private record ResolvedProjectRef(String projectId, String projectName) {
    }

    private record IndexSearchResult(
            List<UserMemoryEntity> rows, boolean degraded, String fallbackReason) {
    }

    public MemoryService(
            UserMemoryMapper memoryMapper,
            UserWorkProfileMapper profileMapper,
            UserMapper userMapper,
            ProjectMapper projectMapper,
            MemoryIndexService memoryIndexService,
            Clock clock) {
        this(memoryMapper, profileMapper, userMapper, projectMapper, memoryIndexService, clock, null);
    }

    @Autowired
    public MemoryService(
            UserMemoryMapper memoryMapper,
            UserWorkProfileMapper profileMapper,
            UserMapper userMapper,
            ProjectMapper projectMapper,
            MemoryIndexService memoryIndexService,
            Clock clock,
            @Nullable GraphStore graphStore) {
        this.memoryMapper = memoryMapper;
        this.profileMapper = profileMapper;
        this.userMapper = userMapper;
        this.projectMapper = projectMapper;
        this.memoryIndexService = memoryIndexService;
        this.graphStore = graphStore;
        this.clock = clock;
    }

    public boolean isMemoryEnabled(String userId) {
        UserWorkProfileEntity profile = profileMapper.selectById(userId);
        return profile == null || Boolean.TRUE.equals(profile.getMemoryEnabled());
    }

    /**
     * 分页与多维筛选查询当前用户的记忆列表。
     */
    @SuppressWarnings("null")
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
        String normalizedScope = normalizeOptionalScopeFilter(scope);
        String normalizedProjectId = CommonUtils.trimToNull(projectId);
        String normalizedCategory = normalizeOptionalCategory(category);
        String normalizedQuery = CommonUtils.trimToNull(query);

        LambdaQueryWrapper<UserMemoryEntity> wrapper = buildListWrapper(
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

        LambdaQueryWrapper<UserMemoryEntity> pinnedWrapper = buildListWrapper(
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
                        row -> toMemoryResponse(
                                row, lookupProjectName(projectNames, row.getProjectId())))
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
        String effectiveTrialId = CommonUtils.trimToNull(evalTrialId);
        String normalizedContent = PreferenceModels.validateUserMemoryContent(content);
        MemoryScope effectiveScope = MemoryScope.fromValue(scope);
        MemoryCategory effectiveCategory = MemoryCategory.fromValue(category);
        boolean effectivePinned = Boolean.TRUE.equals(pinned);
        UserMemorySource effectiveSource = source != null ? source : UserMemorySource.MANUAL;

        ResolvedProjectRef projectRef = resolveProjectForSave(userId, effectiveScope, projectId);
        lockUserForMemoryWrite(userId);
        ensureChatMemoryEnabled(userId, effectiveSource, effectiveTrialId);

        UserMemoryEntity duplicate = memoryMapper.selectOne(
                buildDuplicateWrapper(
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
        memoryMapper.insert(entity);

        if (effectiveTrialId == null) {
            syncMemoryToGraphStore(entity);
            CommonUtils.runAfterCommit(() -> memoryIndexService.indexMemoryAsync(entity));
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
    public void deleteMemoryInContext(
            String userId, String activeProjectId, String evalTrialId, String memoryId) {
        deleteMemoryInternal(
                userId,
                CommonUtils.trimToNull(activeProjectId),
                true,
                CommonUtils.trimToNull(evalTrialId),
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
        deleteProjectMemoriesFromGraphStore(userId, projectId);
        CommonUtils.runAfterCommit(() -> memoryIndexService.deleteProjectMemoriesAsync(userId, projectId));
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
            boolean enforceMemoryEnabled,
            String evalTrialId) {
        String effectiveTrialId = CommonUtils.trimToNull(evalTrialId);
        if (effectiveTrialId == null && enforceMemoryEnabled && !isMemoryEnabled(userId)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "user_memory_disabled");
        }
        String normalizedScope = normalizeOptionalScopeFilter(scopeFilter);
        String effectiveScope = normalizedScope != null ? normalizedScope : "all";
        String normalizedCategory = normalizeOptionalCategory(category);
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

        if (graphStore != null && effectiveTrialId == null) {
            orderedRows = searchViaGraphStore(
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

        Map<String, String> projectNames = resolveProjectNames(userId, orderedRows);
        List<UserMemoryResponse> responses = orderedRows.stream()
                .limit(safeLimit)
                .map(
                        row -> toMemoryResponse(
                                row, lookupProjectName(projectNames, row.getProjectId())))
                .toList();
        return new SearchMemoriesOutcome(
                responses, degraded, fallbackReason);
    }

    private List<UserMemoryEntity> searchViaGraphStore(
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
        List<com.athena.graph.store.StoreSearchHit> hits = graphStore.search(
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
        List<UserMemoryEntity> entities = memoryMapper.selectList(
                new LambdaQueryWrapper<UserMemoryEntity>()
                        .eq(UserMemoryEntity::getUserId, userId)
                        .in(UserMemoryEntity::getId, ids)
                        .isNull(UserMemoryEntity::getEvalTrialId));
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

    private boolean matchesMemoryFilters(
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
    public String buildMemoryPromptContext(
            String userId, String projectId, String userQueryText, String evalTrialId) {
        return buildMemoryPromptSections(userId, projectId, userQueryText, evalTrialId).combined();
    }

    public MemoryPromptSections buildMemoryPromptSections(
            String userId, String projectId, String userQueryText, String evalTrialId) {
        String effectiveTrialId = CommonUtils.trimToNull(evalTrialId);
        if (userId == null
                || userId.isBlank()
                || (effectiveTrialId == null && !isMemoryEnabled(userId))) {
            return MemoryPromptSections.empty();
        }
        String activeProjectId = CommonUtils.trimToNull(projectId);

        List<UserMemoryEntity> pinnedRows = memoryMapper.selectList(
                buildScopedRowsWrapper(userId, activeProjectId, true, effectiveTrialId));
        Map<String, String> projectNames = resolveProjectNames(userId, pinnedRows);
        Set<String> injectedIds = new HashSet<>();
        List<String> pinnedLines = buildPinnedLines(pinnedRows, projectNames, injectedIds);

        List<String> recalledLines = buildRecalledLinesIfQueried(
                userId, activeProjectId, userQueryText, effectiveTrialId, injectedIds);

        return new MemoryPromptSections(
                wrapSection(PromptBoundarySanitizer.USER_PINNED_MEMORIES_TAG, pinnedLines),
                wrapSection(PromptBoundarySanitizer.USER_RECALLED_MEMORIES_TAG, recalledLines));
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
            syncMemoryToGraphStore(row);
            CommonUtils.runAfterCommit(() -> memoryIndexService.indexMemoryAsync(row));
        }

        return toMemoryResponse(row, resolveProjectName(userId, row.getProjectId()));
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
            deleteMemoryFromGraphStore(row);
            String deletedId = row.getId();
            CommonUtils.runAfterCommit(() -> memoryIndexService.deleteMemoryAsync(deletedId));
        }
    }

    private void syncMemoryToGraphStore(UserMemoryEntity row) {
        if (graphStore == null || row == null || row.getUserId() == null) {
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

    private void deleteProjectMemoriesFromGraphStore(String userId, String projectId) {
        if (graphStore == null) {
            return;
        }
        List<String> namespace = List.of("org", "default", "users", userId, "projects", projectId, "memories");
        StoreAccessContext access = StoreAccessContext.user(userId, "default", Set.of(), Set.of());
        List<com.athena.graph.store.StoreItem> items = graphStore.listByPrefix(namespace, 1000, access);
        for (com.athena.graph.store.StoreItem item : items) {
            graphStore.delete(item.namespace(), item.key(), access);
        }
    }

    private void deleteMemoryFromGraphStore(UserMemoryEntity row) {
        if (graphStore == null || row == null || row.getUserId() == null) {
            return;
        }
        StoreAccessContext access = StoreAccessContext.user(row.getUserId(), "default", Set.of(), Set.of());
        graphStore.delete(memoryNamespace(row), row.getId(), access);
    }

    private static List<String> memoryNamespace(UserMemoryEntity row) {
        if (row.getScope() == MemoryScope.PROJECT
                && row.getProjectId() != null
                && !row.getProjectId().isBlank()) {
            return List.of("org", "default", "users", row.getUserId(), "projects", row.getProjectId(), "memories");
        }
        return List.of("org", "default", "users", row.getUserId(), "memories");
    }

    private UserMemoryEntity lockAccessibleMemory(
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

    private ResolvedProjectRef resolveProjectForSave(
            String userId, MemoryScope effectiveScope, String projectId) {
        if (effectiveScope != MemoryScope.PROJECT) {
            return new ResolvedProjectRef(null, null);
        }
        String effectiveProjectId = CommonUtils.trimToNull(projectId);
        if (effectiveProjectId == null) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "memory_project_required");
        }
        ProjectEntity project = findActiveProject(userId, effectiveProjectId);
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
        applyTrialScope(totalWrapper, evalTrialId);
        Long totalCount = memoryMapper.selectCount(totalWrapper);
        if (totalCount != null && totalCount >= MemoryModels.MAX_MEMORIES_PER_USER) {
            throw new DomainException(HttpStatus.CONFLICT, "user_memory_limit_reached");
        }
    }

    private void ensurePinnedQuota(
            String userId, String scope, String projectId, String evalTrialId) {
        Long pinnedCount = memoryMapper.selectCount(
                buildPinnedQuotaWrapper(userId, scope, projectId, evalTrialId));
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
        return buildRecalledLines(outcome.items(), injectedIds);
    }

    @SuppressWarnings("null")
    private ProjectEntity findActiveProject(String userId, String projectId) {
        if (projectId == null || projectId.isBlank()) {
            return null;
        }
        return projectMapper.selectOne(
                new LambdaQueryWrapper<ProjectEntity>()
                        .eq(ProjectEntity::getId, projectId)
                        .eq(ProjectEntity::getOwnerId, userId)
                        .isNull(ProjectEntity::getDeletedAt));
    }

    private String resolveProjectName(String userId, String projectId) {
        ProjectEntity project = findActiveProject(userId, projectId);
        return project != null ? project.getName() : null;
    }

    @SuppressWarnings("null")
    private Map<String, String> resolveProjectNames(String userId, List<UserMemoryEntity> rows) {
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
                buildFallbackSearchWrapper(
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

    private List<UserMemoryEntity> hydrateOrderedCandidates(
            String userId,
            String projectId,
            String effectiveScope,
            String normalizedCategory,
            Boolean pinnedFilter,
            List<String> candidateIds) {
        List<UserMemoryEntity> rows = memoryMapper.selectList(
                buildHydrateWrapper(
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

    private static String normalizeOptionalScopeFilter(String raw) {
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

    private static String normalizeOptionalCategory(String category) {
        if (category == null || category.isBlank()) {
            return null;
        }
        return MemoryCategory.fromValue(category).value();
    }

    private static boolean isRowAccessibleInProject(UserMemoryEntity row, String activeProjectId) {
        if (row.getScope() != MemoryScope.PROJECT) {
            return true;
        }
        return activeProjectId != null && activeProjectId.equals(row.getProjectId());
    }

    private static String lookupProjectName(Map<String, String> projectNames, String projectId) {
        if (projectNames == null || projectId == null || projectId.isBlank()) {
            return null;
        }
        return projectNames.get(projectId);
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

    private static List<String> buildPinnedLines(
            List<UserMemoryEntity> pinnedRows,
            Map<String, String> projectNames,
            Set<String> injectedIds) {
        return collectLines(
                pinnedRows,
                UserMemoryEntity::getId,
                row -> formatPromptMemoryLine(
                        row, lookupProjectName(projectNames, row.getProjectId())),
                Integer.MAX_VALUE,
                MemoryModels.PINNED_TOKEN_BUDGET,
                true,
                false,
                injectedIds);
    }

    private static List<String> buildRecalledLines(
            List<UserMemoryResponse> recalledItems, Set<String> injectedIds) {
        return collectLines(
                recalledItems,
                UserMemoryResponse::id,
                MemoryService::formatPromptMemoryLine,
                MemoryModels.AUTO_RECALL_MAX_ITEMS,
                MemoryModels.AUTO_RECALL_TOKEN_BUDGET,
                false,
                true,
                injectedIds);
    }

    private static <T> List<String> collectLines(
            List<T> items,
            Function<T, String> idExtractor,
            Function<T, String> lineFormatter,
            int maxItems,
            int tokenBudget,
            boolean breakOnOverflow,
            boolean skipAlreadyInjected,
            Set<String> injectedIds) {
        List<String> lines = new ArrayList<>();
        int usedTokens = 0;
        for (T item : items) {
            if (lines.size() >= maxItems) {
                break;
            }
            String id = idExtractor.apply(item);
            if (skipAlreadyInjected && injectedIds.contains(id)) {
                continue;
            }
            String line = lineFormatter.apply(item);
            if (line == null) {
                continue;
            }
            int cost = estimateTokens(lines.isEmpty() ? line : "\n" + line);
            if (usedTokens + cost > tokenBudget) {
                if (breakOnOverflow) {
                    break;
                }
                continue;
            }
            lines.add(line);
            injectedIds.add(id);
            usedTokens += cost;
        }
        return lines;
    }

    private static String wrapSection(String tag, List<String> lines) {
        if (lines.isEmpty()) {
            return null;
        }
        String wrapped = PromptBoundarySanitizer.wrapTag(tag, String.join("\n", lines));
        return wrapped.isEmpty() ? null : wrapped;
    }

    private static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        double total = 0.0;
        for (int i = 0; i < text.length();) {
            int cp = text.codePointAt(i);
            total += Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN ? 1.5 : 0.35;
            i += Character.charCount(cp);
        }
        return Math.max(1, (int) Math.ceil(total));
    }

    private static String formatPromptMemoryLine(UserMemoryEntity row, String projectName) {
        if (row == null) {
            return null;
        }
        return formatLine(
                row.getId(),
                row.getUpdatedAt(),
                row.getScope(),
                projectName,
                row.getCategory(),
                row.getContent());
    }

    private static String formatPromptMemoryLine(UserMemoryResponse item) {
        if (item == null) {
            return null;
        }
        return formatLine(
                item.id(),
                item.updatedAt(),
                item.scope(),
                item.projectName(),
                item.category(),
                item.content());
    }

    private static String formatLine(
            String id,
            Instant updatedAt,
            MemoryScope scope,
            String projectName,
            MemoryCategory category,
            String content) {
        if (content == null || content.isBlank()) {
            return null;
        }
        String safeText = PromptBoundarySanitizer.sanitizeInlineField(content, 500);
        if (safeText.isEmpty()) {
            return null;
        }
        String scopeLabel = formatScopeLabel(scope, projectName);
        String catLabel = (category != null ? category : MemoryCategory.FACT).label();
        String idTag = formatPromptIdTag(id, updatedAt);
        return "- [" + idTag + "] (" + scopeLabel + "/" + catLabel + ") " + safeText;
    }

    private static String formatScopeLabel(MemoryScope scope, String projectName) {
        if (scope != MemoryScope.PROJECT) {
            return "个人";
        }
        return projectName != null && !projectName.isBlank() ? "项目:" + projectName : "项目";
    }

    private static String formatPromptIdTag(String id, Instant updatedAt) {
        if (updatedAt == null) {
            return id;
        }
        return id + " | " + PROMPT_DATE_FORMATTER.format(updatedAt);
    }
}
