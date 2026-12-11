package com.athena.memory.service;

import com.athena.common.Ids;
import com.athena.common.PromptBoundarySanitizer;
import com.athena.memory.model.MemoryModels;
import com.athena.memory.model.MemoryModels.MemoryCategory;
import com.athena.memory.model.MemoryModels.MemoryScope;
import com.athena.memory.model.MemoryModels.SaveMemoryOutcome;
import com.athena.memory.model.MemoryModels.SaveMemoryStatus;
import com.athena.memory.model.MemoryModels.SearchMemoriesOutcome;
import com.athena.memory.service.MemoryIndexService.SearchCandidatesResult;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.preference.entity.UserMemoryEntity;
import com.athena.preference.entity.UserWorkProfileEntity;
import com.athena.preference.mapper.UserMemoryMapper;
import com.athena.preference.mapper.UserWorkProfileMapper;
import com.athena.preference.model.PreferenceModels;
import com.athena.preference.model.PreferenceModels.UserMemoryListResponse;
import com.athena.preference.model.PreferenceModels.UserMemoryResponse;
import com.athena.preference.model.UserMemorySource;
import com.athena.project.entity.ProjectEntity;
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
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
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

    private static final DateTimeFormatter PROMPT_DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.of("Asia/Shanghai"));

    private final UserMemoryMapper memoryMapper;
    private final UserWorkProfileMapper profileMapper;
    private final UserMapper userMapper;
    private final ProjectMapper projectMapper;
    private final MemoryIndexService memoryIndexService;
    private final Clock clock;

    @Autowired
    public MemoryService(
            UserMemoryMapper memoryMapper,
            UserWorkProfileMapper profileMapper,
            UserMapper userMapper,
            ProjectMapper projectMapper,
            Optional<MemoryIndexService> memoryIndexService,
            Clock clock) {
        this(
                memoryMapper,
                profileMapper,
                userMapper,
                projectMapper,
                memoryIndexService != null ? memoryIndexService.orElse(null) : null,
                clock);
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
        this.projectMapper = projectMapper;
        this.memoryIndexService = memoryIndexService;
        this.clock = clock != null ? clock : Clock.systemUTC();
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
            Integer page,
            Integer pageSize) {
        String normalizedScope = normalizeOptionalScopeFilter(scope);
        String normalizedProjectId = trimToNull(projectId);
        String normalizedCategory = category != null && !category.isBlank() ? MemoryCategory.fromValue(category).value()
                : null;
        String normalizedQuery = trimToNull(query);
        int safePage = page != null && page >= 1 ? page : 1;
        int safePageSize = pageSize != null
                ? Math.max(1, Math.min(MemoryModels.MAX_PAGE_SIZE, pageSize))
                : MemoryModels.DEFAULT_PAGE_SIZE;

        LambdaQueryWrapper<UserMemoryEntity> wrapper = buildListWrapper(
                userId, normalizedScope, normalizedProjectId, normalizedCategory, pinned, normalizedQuery);
        wrapper.orderByDesc(UserMemoryEntity::getPinned)
                .orderByDesc(UserMemoryEntity::getUpdatedAt)
                .orderByDesc(UserMemoryEntity::getId);

        Page<UserMemoryEntity> pageReq = new Page<>(safePage, safePageSize);
        Page<UserMemoryEntity> resultPage = memoryMapper.selectPage(pageReq, wrapper);
        List<UserMemoryEntity> rows;
        int total;
        if (resultPage != null) {
            rows = resultPage.getRecords() != null ? resultPage.getRecords() : List.of();
            total = (int) resultPage.getTotal();
        } else {
            rows = memoryMapper.selectList(wrapper);
            total = rows.size();
        }

        // 计算当前筛选作用域下的常驻数量
        LambdaQueryWrapper<UserMemoryEntity> pinnedWrapper = buildListWrapper(
                userId, normalizedScope, normalizedProjectId, normalizedCategory, true, normalizedQuery);
        Long pinnedCountRaw = memoryMapper.selectCount(pinnedWrapper);
        int pinnedCount = pinnedCountRaw != null ? pinnedCountRaw.intValue() : 0;

        Map<String, String> projectNames = resolveProjectNames(userId, rows);
        List<UserMemoryResponse> items = rows.stream()
                .map(row -> toMemoryResponse(row, lookupProjectName(projectNames, row.getProjectId())))
                .toList();
        return new UserMemoryListResponse(
                items,
                total,
                MemoryModels.MAX_MEMORIES_PER_USER,
                safePage,
                safePageSize,
                pinnedCount,
                MemoryModels.MAX_PINNED_PER_SCOPE);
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
    @SuppressWarnings("null")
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
        String effectiveTrialId = trimToNull(evalTrialId);
        String normalizedContent = PreferenceModels.validateUserMemoryContent(content);
        MemoryScope effectiveScope = MemoryScope.fromValue(scope);
        MemoryCategory effectiveCategory = MemoryCategory.fromValue(category);
        boolean effectivePinned = Boolean.TRUE.equals(pinned);
        UserMemorySource effectiveSource = source != null ? source : UserMemorySource.MANUAL;

        String effectiveProjectId = null;
        String projectName = null;
        if (effectiveScope == MemoryScope.PROJECT) {
            effectiveProjectId = trimToNull(projectId);
            if (effectiveProjectId == null) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "memory_project_required");
            }
            ProjectEntity project = findActiveProject(userId, effectiveProjectId);
            if (project == null) {
                throw new DomainException(HttpStatus.NOT_FOUND, "project_not_found");
            }
            projectName = project.getName();
        }

        // 锁定用户行，串行化同一用户的配额校验与精确去重写入
        UserEntity lockedUser = userMapper.selectByIdForUpdate(userId);
        if (lockedUser == null) {
            throw new DomainException(HttpStatus.UNAUTHORIZED, "user_not_found");
        }

        if (effectiveTrialId == null
                && (effectiveSource == UserMemorySource.CHAT_EXPLICIT
                        || effectiveSource == UserMemorySource.CHAT_AUTO)) {
            if (!isMemoryEnabled(userId)) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "user_memory_disabled");
            }
        }

        // 同作用域精确去重
        LambdaQueryWrapper<UserMemoryEntity> dupWrapper = new LambdaQueryWrapper<UserMemoryEntity>()
                .eq(UserMemoryEntity::getUserId, userId)
                .eq(UserMemoryEntity::getScope, effectiveScope.value())
                .eq(UserMemoryEntity::getContent, normalizedContent);
        applyTrialScope(dupWrapper, effectiveTrialId);
        if (effectiveProjectId != null) {
            dupWrapper.eq(UserMemoryEntity::getProjectId, effectiveProjectId);
        } else {
            dupWrapper.isNull(UserMemoryEntity::getProjectId);
        }
        dupWrapper.last("LIMIT 1");
        UserMemoryEntity duplicate = memoryMapper.selectOne(dupWrapper);
        if (duplicate != null) {
            return new SaveMemoryOutcome(
                    SaveMemoryStatus.UNCHANGED, toMemoryResponse(duplicate, projectName));
        }

        LambdaQueryWrapper<UserMemoryEntity> totalWrapper = new LambdaQueryWrapper<UserMemoryEntity>()
                .eq(UserMemoryEntity::getUserId, userId);
        applyTrialScope(totalWrapper, effectiveTrialId);
        Long totalCount = memoryMapper.selectCount(totalWrapper);
        if (totalCount != null && totalCount >= MemoryModels.MAX_MEMORIES_PER_USER) {
            throw new DomainException(HttpStatus.CONFLICT, "user_memory_limit_reached");
        }

        if (effectivePinned) {
            ensurePinnedQuota(userId, effectiveScope.value(), effectiveProjectId, effectiveTrialId);
        }

        Instant now = clock.instant();
        UserMemoryEntity entity = new UserMemoryEntity();
        entity.setId(Ids.newId("umem"));
        entity.setUserId(userId);
        entity.setScope(effectiveScope.value());
        entity.setProjectId(effectiveProjectId);
        entity.setCategory(effectiveCategory.value());
        entity.setPinned(effectivePinned);
        entity.setContent(normalizedContent);
        entity.setSource(effectiveSource.value());
        entity.setSourceSessionId(trimToNull(sourceSessionId));
        entity.setEvalTrialId(effectiveTrialId);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        memoryMapper.insert(entity);

        if (effectiveTrialId == null && memoryIndexService != null) {
            UserMemoryEntity snapshot = entity;
            runAfterCommit(() -> memoryIndexService.indexMemoryAsync(snapshot));
        }

        return new SaveMemoryOutcome(
                SaveMemoryStatus.CREATED, toMemoryResponse(entity, projectName));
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
                trimToNull(activeProjectId),
                true,
                trimToNull(evalTrialId),
                memoryId,
                content,
                category,
                pinned);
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
        String normalizedCategory = category != null ? MemoryCategory.fromValue(category).value() : null;

        LambdaQueryWrapper<UserMemoryEntity> rowWrapper = new LambdaQueryWrapper<UserMemoryEntity>()
                .eq(UserMemoryEntity::getId, memoryId)
                .eq(UserMemoryEntity::getUserId, userId);
        applyTrialScope(rowWrapper, evalTrialId);
        rowWrapper.last("FOR UPDATE");
        UserMemoryEntity row = memoryMapper.selectOne(rowWrapper);
        if (row == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "user_memory_not_found");
        }
        if (enforceProjectScope && !isRowAccessibleInProject(row, activeProjectId)) {
            throw new DomainException(HttpStatus.NOT_FOUND, "user_memory_not_found");
        }

        boolean wasPinned = Boolean.TRUE.equals(row.getPinned());
        if (Boolean.TRUE.equals(pinned) && !wasPinned) {
            String rowScope = row.getScope() != null ? row.getScope() : MemoryScope.PERSONAL.value();
            ensurePinnedQuota(userId, rowScope, row.getProjectId(), evalTrialId);
        }

        boolean contentChanged = normalizedContent != null && !normalizedContent.equals(row.getContent());
        if (contentChanged) {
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

        if (evalTrialId == null && memoryIndexService != null) {
            UserMemoryEntity snapshot = row;
            runAfterCommit(() -> memoryIndexService.indexMemoryAsync(snapshot));
        }

        String projectName = resolveProjectName(userId, row.getProjectId());
        return toMemoryResponse(row, projectName);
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
        deleteMemoryInternal(userId, trimToNull(activeProjectId), true, trimToNull(evalTrialId), memoryId);
    }

    private void deleteMemoryInternal(
            String userId,
            String activeProjectId,
            boolean enforceProjectScope,
            String evalTrialId,
            String memoryId) {
        LambdaQueryWrapper<UserMemoryEntity> rowWrapper = new LambdaQueryWrapper<UserMemoryEntity>()
                .eq(UserMemoryEntity::getId, memoryId)
                .eq(UserMemoryEntity::getUserId, userId);
        applyTrialScope(rowWrapper, evalTrialId);
        rowWrapper.last("FOR UPDATE");
        UserMemoryEntity row = memoryMapper.selectOne(rowWrapper);
        if (row == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "user_memory_not_found");
        }
        if (enforceProjectScope && !isRowAccessibleInProject(row, activeProjectId)) {
            throw new DomainException(HttpStatus.NOT_FOUND, "user_memory_not_found");
        }
        memoryMapper.deleteById(row.getId());
        if (evalTrialId == null && memoryIndexService != null) {
            String deletedId = row.getId();
            runAfterCommit(() -> memoryIndexService.deleteMemoryAsync(deletedId));
        }
    }

    /**
     * 随项目删除一并清理该项目下的全部项目记忆及 Qdrant 向量（不影响个人全局记忆）。
     */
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
        if (memoryIndexService != null) {
            runAfterCommit(() -> memoryIndexService.deleteProjectMemoriesAsync(userId, projectId));
        }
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
        String effectiveTrialId = trimToNull(evalTrialId);
        if (effectiveTrialId == null && enforceMemoryEnabled && !isMemoryEnabled(userId)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "user_memory_disabled");
        }
        String normalizedScope = normalizeOptionalScopeFilter(scopeFilter);
        String effectiveScope = normalizedScope != null ? normalizedScope : "all";
        String normalizedCategory = category != null && !category.isBlank() ? MemoryCategory.fromValue(category).value()
                : null;
        String activeProjectId = trimToNull(projectId);
        if ("project".equals(effectiveScope) && activeProjectId == null) {
            return new SearchMemoriesOutcome(List.of(), false, null);
        }
        int safeLimit = Math.max(1, Math.min(MemoryModels.MAX_TOOL_SEARCH_LIMIT, limit));
        String normalizedQuery = trimToNull(query);
        if (normalizedQuery == null) {
            return new SearchMemoriesOutcome(List.of(), false, null);
        }

        boolean degraded = false;
        String fallbackReason = null;
        List<UserMemoryEntity> orderedRows = List.of();

        if (effectiveTrialId == null && memoryIndexService != null && memoryIndexService.isAvailable()) {
            SearchCandidatesResult candidates = memoryIndexService.searchCandidates(
                    userId,
                    activeProjectId,
                    effectiveScope,
                    normalizedCategory,
                    pinnedFilter,
                    normalizedQuery,
                    safeLimit,
                    timeoutMs);
            degraded = candidates.degraded();
            if (degraded) {
                fallbackReason = "qdrant_or_embedding_degraded";
            }
            if (!candidates.memoryIds().isEmpty()) {
                orderedRows = hydrateOrderedCandidates(userId, activeProjectId, effectiveScope, candidates.memoryIds());
            }
        } else if (effectiveTrialId == null) {
            degraded = true;
            fallbackReason = "index_unavailable";
        }

        if (orderedRows.size() < safeLimit) {
            List<UserMemoryEntity> pgRows = fallbackPostgresSearch(
                    userId,
                    activeProjectId,
                    effectiveScope,
                    normalizedCategory,
                    pinnedFilter,
                    normalizedQuery,
                    safeLimit,
                    effectiveTrialId);
            if (!pgRows.isEmpty()) {
                Set<String> seenIds = new HashSet<>(orderedRows.size());
                List<UserMemoryEntity> merged = new ArrayList<>(orderedRows);
                for (UserMemoryEntity row : orderedRows) {
                    seenIds.add(row.getId());
                }
                for (UserMemoryEntity row : pgRows) {
                    if (seenIds.add(row.getId())) {
                        merged.add(row);
                        // 当 Qdrant 健康但未命中该记录（如 V8 存量迁移记忆或历史索引失败）时，异步自愈补建索引
                        if (effectiveTrialId == null
                                && !degraded
                                && memoryIndexService != null
                                && memoryIndexService.isAvailable()) {
                            memoryIndexService.indexMemoryAsync(row);
                        }
                    }
                    if (merged.size() >= safeLimit) {
                        break;
                    }
                }
                orderedRows = merged;
            }
        }

        Map<String, String> projectNames = resolveProjectNames(userId, orderedRows);
        List<UserMemoryResponse> responses = orderedRows.stream()
                .limit(safeLimit)
                .map(row -> toMemoryResponse(row, lookupProjectName(projectNames, row.getProjectId())))
                .toList();
        return new SearchMemoriesOutcome(responses, degraded, fallbackReason);
    }

    /**
     * 拆分常驻记忆与本轮动态召回记忆，支持 KV Prompt Cache 前缀稳定化。
     */
    public record MemoryPromptSections(String pinnedSection, String recalledSection) {

        public static MemoryPromptSections empty() {
            return new MemoryPromptSections(null, null);
        }

        public String combined() {
            if ((pinnedSection == null || pinnedSection.isBlank())
                    && (recalledSection == null || recalledSection.isBlank())) {
                return null;
            }
            if (pinnedSection == null || pinnedSection.isBlank()) {
                return recalledSection;
            }
            if (recalledSection == null || recalledSection.isBlank()) {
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
        String effectiveTrialId = trimToNull(evalTrialId);
        if (userId == null || userId.isBlank() || (effectiveTrialId == null && !isMemoryEnabled(userId))) {
            return MemoryPromptSections.empty();
        }
        String activeProjectId = trimToNull(projectId);

        // 1. 加载个人 + 当前项目的常驻记忆
        List<UserMemoryEntity> pinnedRows = loadScopedRows(userId, activeProjectId, true, effectiveTrialId);
        Map<String, String> projectNames = resolveProjectNames(userId, pinnedRows);

        List<String> pinnedLines = new ArrayList<>();
        Set<String> injectedIds = new HashSet<>();
        int usedPinnedTokens = 0;
        for (UserMemoryEntity row : pinnedRows) {
            String line = formatPromptMemoryLine(row, lookupProjectName(projectNames, row.getProjectId()));
            if (line == null) {
                continue;
            }
            String candidate = pinnedLines.isEmpty() ? line : "\n" + line;
            int cost = estimateTokens(candidate);
            if (usedPinnedTokens + cost > MemoryModels.PINNED_TOKEN_BUDGET) {
                break;
            }
            pinnedLines.add(line);
            injectedIds.add(row.getId());
            usedPinnedTokens += cost;
        }

        // 2. 基于当前用户消息轻量自动召回普通记忆（1.5s 超时，失败静默降级）
        List<String> recalledLines = new ArrayList<>();
        if (userQueryText != null && !userQueryText.isBlank()) {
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
            int usedRecallTokens = 0;
            for (UserMemoryResponse item : outcome.items()) {
                if (recalledLines.size() >= MemoryModels.AUTO_RECALL_MAX_ITEMS) {
                    break;
                }
                if (injectedIds.contains(item.id())) {
                    continue;
                }
                String line = formatPromptMemoryLine(item);
                if (line == null) {
                    continue;
                }
                String candidate = recalledLines.isEmpty() ? line : "\n" + line;
                int cost = estimateTokens(candidate);
                if (usedRecallTokens + cost > MemoryModels.AUTO_RECALL_TOKEN_BUDGET) {
                    continue;
                }
                recalledLines.add(line);
                injectedIds.add(item.id());
                usedRecallTokens += cost;
            }
        }

        String pinnedSection = null;
        if (!pinnedLines.isEmpty()) {
            String wrapped = PromptBoundarySanitizer.wrapTag(
                    PromptBoundarySanitizer.USER_PINNED_MEMORIES_TAG,
                    String.join("\n", pinnedLines));
            if (!wrapped.isEmpty()) {
                pinnedSection = wrapped;
            }
        }
        String recalledSection = null;
        if (!recalledLines.isEmpty()) {
            String wrapped = PromptBoundarySanitizer.wrapTag(
                    PromptBoundarySanitizer.USER_RECALLED_MEMORIES_TAG,
                    String.join("\n", recalledLines));
            if (!wrapped.isEmpty()) {
                recalledSection = wrapped;
            }
        }
        return new MemoryPromptSections(pinnedSection, recalledSection);
    }

    private List<UserMemoryEntity> loadScopedRows(
            String userId, String projectId, Boolean pinned, String evalTrialId) {
        LambdaQueryWrapper<UserMemoryEntity> wrapper = new LambdaQueryWrapper<UserMemoryEntity>()
                .eq(UserMemoryEntity::getUserId, userId);
        applyTrialScope(wrapper, evalTrialId);
        if (projectId != null) {
            wrapper.and(
                    w -> w.eq(UserMemoryEntity::getScope, MemoryScope.PERSONAL.value())
                            .or(
                                    p -> p.eq(UserMemoryEntity::getScope, MemoryScope.PROJECT.value())
                                            .eq(UserMemoryEntity::getProjectId, projectId)));
        } else {
            wrapper.eq(UserMemoryEntity::getScope, MemoryScope.PERSONAL.value());
        }
        if (pinned != null) {
            wrapper.eq(UserMemoryEntity::getPinned, pinned);
        }
        wrapper.orderByDesc(UserMemoryEntity::getUpdatedAt).orderByDesc(UserMemoryEntity::getId);
        return memoryMapper.selectList(wrapper);
    }

    private List<UserMemoryEntity> hydrateOrderedCandidates(
            String userId, String projectId, String effectiveScope, List<String> candidateIds) {
        LambdaQueryWrapper<UserMemoryEntity> wrapper = new LambdaQueryWrapper<UserMemoryEntity>()
                .eq(UserMemoryEntity::getUserId, userId)
                .in(UserMemoryEntity::getId, candidateIds);
        applyTrialScope(wrapper, null);
        applyScopeFilter(wrapper, projectId, effectiveScope);
        List<UserMemoryEntity> rows = memoryMapper.selectList(wrapper);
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

    private List<UserMemoryEntity> fallbackPostgresSearch(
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
        String[] terms = query.trim().split("\\s+");
        wrapper.and(
                w -> {
                    w.like(UserMemoryEntity::getContent, query.trim());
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
        return memoryMapper.selectList(wrapper);
    }

    private static void applyScopeFilter(
            LambdaQueryWrapper<UserMemoryEntity> wrapper, String projectId, String effectiveScope) {
        if ("personal".equals(effectiveScope) || (projectId == null && !"project".equals(effectiveScope))) {
            wrapper.eq(UserMemoryEntity::getScope, MemoryScope.PERSONAL.value());
        } else if ("project".equals(effectiveScope)) {
            wrapper.eq(UserMemoryEntity::getScope, MemoryScope.PROJECT.value())
                    .eq(UserMemoryEntity::getProjectId, projectId);
        } else {
            wrapper.and(
                    w -> w.eq(UserMemoryEntity::getScope, MemoryScope.PERSONAL.value())
                            .or(
                                    p -> p.eq(UserMemoryEntity::getScope, MemoryScope.PROJECT.value())
                                            .eq(UserMemoryEntity::getProjectId, projectId)));
        }
    }

    private LambdaQueryWrapper<UserMemoryEntity> buildListWrapper(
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

    private void ensurePinnedQuota(
            String userId, String scope, String projectId, String evalTrialId) {
        LambdaQueryWrapper<UserMemoryEntity> wrapper = new LambdaQueryWrapper<UserMemoryEntity>()
                .eq(UserMemoryEntity::getUserId, userId)
                .eq(UserMemoryEntity::getScope, scope)
                .eq(UserMemoryEntity::getPinned, true);
        applyTrialScope(wrapper, evalTrialId);
        if (projectId != null) {
            wrapper.eq(UserMemoryEntity::getProjectId, projectId);
        } else {
            wrapper.isNull(UserMemoryEntity::getProjectId);
        }
        Long pinnedCount = memoryMapper.selectCount(wrapper);
        if (pinnedCount != null && pinnedCount >= MemoryModels.MAX_PINNED_PER_SCOPE) {
            throw new DomainException(HttpStatus.CONFLICT, "memory_pinned_limit_reached");
        }
    }

    private static void applyTrialScope(
            LambdaQueryWrapper<UserMemoryEntity> wrapper, String evalTrialId) {
        if (evalTrialId == null || evalTrialId.isBlank()) {
            wrapper.isNull(UserMemoryEntity::getEvalTrialId);
        } else {
            wrapper.eq(UserMemoryEntity::getEvalTrialId, evalTrialId);
        }
    }

    private ProjectEntity findActiveProject(String userId, String projectId) {
        if (projectMapper == null || projectId == null || projectId.isBlank()) {
            return null;
        }
        return projectMapper.selectOne(
                new LambdaQueryWrapper<ProjectEntity>()
                        .eq(ProjectEntity::getId, projectId)
                        .eq(ProjectEntity::getOwnerId, userId)
                        .isNull(ProjectEntity::getDeletedAt));
    }

    private String resolveProjectName(String userId, String projectId) {
        if (projectId == null || projectId.isBlank() || projectMapper == null) {
            return null;
        }
        ProjectEntity project = findActiveProject(userId, projectId);
        return project != null ? project.getName() : null;
    }

    private static boolean isRowAccessibleInProject(UserMemoryEntity row, String activeProjectId) {
        if (!MemoryScope.PROJECT.value().equals(row.getScope())) {
            return true;
        }
        return activeProjectId != null && activeProjectId.equals(row.getProjectId());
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

    private static String lookupProjectName(Map<String, String> projectNames, String projectId) {
        if (projectNames == null || projectId == null || projectId.isBlank()) {
            return null;
        }
        return projectNames.get(projectId);
    }

    private Map<String, String> resolveProjectNames(String userId, List<UserMemoryEntity> rows) {
        if (projectMapper == null || rows == null || rows.isEmpty()) {
            return new HashMap<>();
        }
        Set<String> projectIds = rows.stream()
                .map(UserMemoryEntity::getProjectId)
                .filter(Objects::nonNull)
                .filter(id -> !id.isBlank())
                .collect(java.util.stream.Collectors.toSet());
        if (projectIds.isEmpty()) {
            return new HashMap<>();
        }
        List<ProjectEntity> projects =
                projectMapper.selectList(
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

    private static String formatPromptMemoryLine(UserMemoryEntity row, String projectName) {
        if (row == null || row.getContent() == null || row.getContent().isBlank()) {
            return null;
        }
        String scopeLabel = MemoryScope.PROJECT.value().equals(row.getScope())
                ? (projectName != null && !projectName.isBlank() ? "项目:" + projectName : "项目")
                : "个人";
        String catLabel = MemoryCategory.fromValue(row.getCategory()).label();
        String safeText = PromptBoundarySanitizer.sanitizeInlineField(row.getContent(), 500);
        if (safeText.isEmpty()) {
            return null;
        }
        String idTag = formatPromptIdTag(row.getId(), row.getUpdatedAt());
        return "- [" + idTag + "] (" + scopeLabel + "/" + catLabel + ") " + safeText;
    }

    private static String formatPromptMemoryLine(UserMemoryResponse item) {
        if (item == null || item.content() == null || item.content().isBlank()) {
            return null;
        }
        String scopeLabel = MemoryScope.PROJECT.value().equals(item.scope())
                ? (item.projectName() != null && !item.projectName().isBlank()
                        ? "项目:" + item.projectName()
                        : "项目")
                : "个人";
        String catLabel = MemoryCategory.fromValue(item.category()).label();
        String safeText = PromptBoundarySanitizer.sanitizeInlineField(item.content(), 500);
        if (safeText.isEmpty()) {
            return null;
        }
        String idTag = formatPromptIdTag(item.id(), item.updatedAt());
        return "- [" + idTag + "] (" + scopeLabel + "/" + catLabel + ") " + safeText;
    }

    private static String formatPromptIdTag(String id, Instant updatedAt) {
        if (updatedAt == null) {
            return id;
        }
        return id + " | " + PROMPT_DATE_FORMATTER.format(updatedAt);
    }

    static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        double total = 0.0;
        for (int i = 0; i < text.length();) {
            int cp = text.codePointAt(i);
            if (Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN) {
                total += 1.5;
            } else {
                total += 0.35;
            }
            i += Character.charCount(cp);
        }
        return Math.max(1, (int) Math.ceil(total));
    }

    private static String normalizeOptionalScopeFilter(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if ("all".equals(normalized)) {
            return "all";
        }
        if ("personal".equals(normalized) || "project".equals(normalized)) {
            return normalized;
        }
        throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "memory_scope_invalid");
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    public static UserMemoryResponse toMemoryResponse(UserMemoryEntity row, String projectName) {
        String scope = row.getScope() != null ? row.getScope() : MemoryScope.PERSONAL.value();
        String category = row.getCategory() != null ? row.getCategory() : MemoryCategory.FACT.value();
        boolean pinned = Boolean.TRUE.equals(row.getPinned());
        return new UserMemoryResponse(
                row.getId(),
                row.getContent(),
                scope,
                row.getProjectId(),
                projectName,
                category,
                pinned,
                UserMemorySource.fromValue(row.getSource()),
                row.getSourceSessionId(),
                row.getCreatedAt(),
                row.getUpdatedAt());
    }
}
