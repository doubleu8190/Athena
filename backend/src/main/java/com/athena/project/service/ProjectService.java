package com.athena.project.service;

import com.athena.common.CommonUtils;
import com.athena.common.Ids;
import com.athena.graph.store.GraphStore;
import com.athena.graph.store.StoreAccessContext;
import com.athena.project.entity.ProjectEntity;
import com.athena.project.event.ProjectDeletedEvent;
import com.athena.project.mapper.ProjectMapper;
import com.athena.project.model.ProjectModels.ProjectCreateRequest;
import com.athena.project.model.ProjectModels.ProjectListResponse;
import com.athena.project.model.ProjectModels.ProjectResponse;
import com.athena.project.model.ProjectModels.ProjectUpdateRequest;
import com.athena.session.mapper.SessionMapper;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 项目目录应用服务。
 */
@Service
public class ProjectService {

    public static final int MAX_PROJECT_NAME_LENGTH = 120;
    public static final int MAX_PROJECT_DESCRIPTION_LENGTH = 500;
    public static final int MAX_PROJECT_INSTRUCTIONS_LENGTH = 8000;
    public static final int MAX_PROJECT_DEFAULT_SKILLS = 20;
    public static final int MAX_SKILL_ID_LENGTH = 128;
    public static final int MAX_PAGE_SIZE = 100;

    private final ProjectMapper projectMapper;
    private final SessionMapper sessionMapper;
    private final Clock clock;
    private final ApplicationEventPublisher eventPublisher;
    private final GraphStore graphStore;

    public ProjectService(
            ProjectMapper projectMapper,
            SessionMapper sessionMapper,
            Clock clock,
            ApplicationEventPublisher eventPublisher) {
        this(projectMapper, sessionMapper, clock, eventPublisher, null);
    }

    @Autowired
    public ProjectService(
            ProjectMapper projectMapper,
            SessionMapper sessionMapper,
            Clock clock,
            ApplicationEventPublisher eventPublisher,
            @Nullable GraphStore graphStore) {
        this.projectMapper = projectMapper;
        this.sessionMapper = sessionMapper;
        this.clock = clock;
        this.eventPublisher = eventPublisher;
        this.graphStore = graphStore;
    }

    /**
     * 创建允许重名的规范化项目。
     */
    @Transactional(rollbackFor = Exception.class)
    public ProjectResponse create(String ownerId, ProjectCreateRequest request) {
        String owner = requireOwnerId(ownerId);
        String name = normalizeName(request.name());
        String description = normalizeDescription(request.description());
        String instructions = normalizeInstructions(request.instructions());
        List<String> defaultSkillIds = normalizeDefaultSkillIds(request.defaultSkillIds());

        Instant now = clock.instant();
        ProjectEntity entity = new ProjectEntity();
        entity.setId(Ids.newId("proj"));
        entity.setOwnerId(owner);
        entity.setName(name);
        entity.setDescription(description);
        entity.setInstructions(instructions);
        entity.setDefaultSkillIds(defaultSkillIds);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        entity.setDeletedAt(null);
        projectMapper.insert(entity);
        syncProjectInstructionsToGraphStore(entity);
        return ProjectResponse.fromEntity(entity);
    }

    /**
     * 读取当前用户的未删除项目。
     */
    @SuppressWarnings("null")
    public ProjectResponse get(String ownerId, String projectId) {
        String owner = requireOwnerId(ownerId);
        ProjectEntity entity = projectMapper.selectOne(
                new LambdaQueryWrapper<ProjectEntity>()
                        .eq(ProjectEntity::getId, projectId)
                        .eq(ProjectEntity::getOwnerId, owner)
                        .isNull(ProjectEntity::getDeletedAt));
        if (entity == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "project_not_found");
        }
        return ProjectResponse.fromEntity(entity);
    }

    /**
     * 分页读取当前用户的未删除项目（按 updated_at DESC, id DESC 排序）。
     */
    @SuppressWarnings("null")
    public ProjectListResponse list(String ownerId, int page, int pageSize) {
        String owner = requireOwnerId(ownerId);
        if (page < 1 || pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_pagination");
        }
        Page<ProjectEntity> pageRequest = new Page<>(page, pageSize);
        Page<ProjectEntity> result = projectMapper.selectPage(
                pageRequest,
                new LambdaQueryWrapper<ProjectEntity>()
                        .eq(ProjectEntity::getOwnerId, owner)
                        .isNull(ProjectEntity::getDeletedAt)
                        .orderByDesc(ProjectEntity::getUpdatedAt)
                        .orderByDesc(ProjectEntity::getId));
        List<ProjectResponse> items = result.getRecords().stream()
                .map(ProjectResponse::fromEntity)
                .toList();
        return new ProjectListResponse(items, result.getTotal(), page, pageSize);
    }

    /**
     * 局部更新未删除项目的名称、简介、背景指令或默认技能集合。
     */
    @Transactional(rollbackFor = Exception.class)
    public ProjectResponse update(
            String ownerId, String projectId, ProjectUpdateRequest request) {
        if (request == null || !request.hasAnyField()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "project_update_invalid");
        }
        String owner = requireOwnerId(ownerId);
        boolean updateName = request.name() != null;
        boolean updateDescription = request.description() != null;
        boolean updateInstructions = request.instructions() != null;
        boolean updateDefaultSkills = request.defaultSkillIds() != null;

        String normalizedName = updateName ? normalizeName(request.name().orElse(null)) : null;
        String normalizedDescription =
                updateDescription ? normalizeDescription(request.description().orElse(null)) : null;
        String normalizedInstructions =
                updateInstructions ? normalizeInstructions(request.instructions().orElse(null)) : null;
        List<String> normalizedSkills =
                updateDefaultSkills ? normalizeDefaultSkillIds(request.defaultSkillIds().orElse(null)) : null;

        ProjectEntity existing = projectMapper.selectByIdAndOwnerForUpdate(projectId, owner);
        if (existing == null || existing.getDeletedAt() != null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "project_not_found");
        }

        Instant now = clock.instant();
        if (updateName) {
            existing.setName(normalizedName);
        }
        if (updateDescription) {
            existing.setDescription(normalizedDescription);
        }
        if (updateInstructions) {
            existing.setInstructions(normalizedInstructions);
        }
        if (updateDefaultSkills) {
            existing.setDefaultSkillIds(normalizedSkills);
        } else if (existing.getDefaultSkillIds() == null) {
            existing.setDefaultSkillIds(List.of());
        }
        existing.setUpdatedAt(now);
        projectMapper.updateProjectFields(existing);
        syncProjectInstructionsToGraphStore(existing);
        return ProjectResponse.fromEntity(existing);
    }

    /**
     * 软删除项目；detachSessions=true 时在事务内检查无活跃 Run 后解绑关联会话，否则存在会话返回 409。
     */
    @SuppressWarnings("null")
    @Transactional(rollbackFor = Exception.class)
    public void delete(String ownerId, String projectId, boolean detachSessions) {
        String owner = requireOwnerId(ownerId);
        ProjectEntity locked = projectMapper.selectByIdAndOwnerForUpdate(projectId, owner);
        if (locked == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "project_not_found");
        }
        if (locked.getDeletedAt() != null) {
            // 重复软删除保持幂等
            return;
        }

        if (detachSessions) {
            // 锁定该项目下全部未删除会话，确保检查活跃 Run 与解绑在同一事务内原子完成
            List<String> boundSessionIds = sessionMapper.selectActiveSessionIdsByProjectForUpdate(owner, projectId);
            if (!boundSessionIds.isEmpty()) {
                long activeRuns = sessionMapper.countActiveRunsBySessionIds(boundSessionIds);
                if (activeRuns > 0) {
                    throw new DomainException(HttpStatus.CONFLICT, "session_has_active_run");
                }
                sessionMapper.detachProjectSessions(owner, projectId);
            }
        } else {
            boolean hasActiveSession = sessionMapper.hasActiveSessionForProject(owner, projectId);
            if (hasActiveSession) {
                throw new DomainException(HttpStatus.CONFLICT, "project_has_sessions");
            }
        }

        // 清理项目与知识库绑定并发布项目删除事件以同步清理项目级记忆，随后执行软删除
        projectMapper.deleteProjectKnowledgeBindings(projectId, owner);
        deleteProjectInstructionsFromGraphStore(owner, projectId);
        eventPublisher.publishEvent(new ProjectDeletedEvent(owner, projectId));
        Instant now = clock.instant();
        projectMapper.update(
                null,
                new LambdaUpdateWrapper<ProjectEntity>()
                        .eq(ProjectEntity::getId, projectId)
                        .eq(ProjectEntity::getOwnerId, owner)
                        .isNull(ProjectEntity::getDeletedAt)
                        .set(ProjectEntity::getDeletedAt, now)
                        .set(ProjectEntity::getUpdatedAt, now));
    }

    private static String requireOwnerId(String ownerId) {
        if (ownerId == null || ownerId.trim().isEmpty()) {
            throw new IllegalArgumentException("owner_id_required");
        }
        return ownerId.trim();
    }

    private static String normalizeName(String name) {
        return normalizeText(name, true, false, MAX_PROJECT_NAME_LENGTH, "project_name_invalid");
    }

    private static String normalizeDescription(String description) {
        return normalizeText(
                description, false, false, MAX_PROJECT_DESCRIPTION_LENGTH, "project_description_invalid");
    }

    private static String normalizeInstructions(String instructions) {
        return normalizeText(
                instructions, false, true, MAX_PROJECT_INSTRUCTIONS_LENGTH, "project_instructions_invalid");
    }

    private static String normalizeText(
            String value, boolean required, boolean allowMultiline, int maxLen, String errorCode) {
        if (value == null) {
            if (required) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, errorCode);
            }
            return null;
        }
        if (CommonUtils.containsControlChar(value, allowMultiline)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, errorCode);
        }
        String normalized = value.trim();
        if (normalized.isEmpty()) {
            if (required) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, errorCode);
            }
            return null;
        }
        if (normalized.length() > maxLen) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, errorCode);
        }
        return normalized;
    }

    private static List<String> normalizeDefaultSkillIds(List<String> values) {
        if (values == null) {
            return List.of();
        }
        if (values.size() > MAX_PROJECT_DEFAULT_SKILLS) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "project_default_skill_ids_invalid");
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String item : values) {
            if (item == null || CommonUtils.containsControlChar(item, false)) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "project_default_skill_ids_invalid");
            }
            String cleaned = item.trim();
            if (cleaned.isEmpty() || cleaned.length() > MAX_SKILL_ID_LENGTH) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "project_default_skill_ids_invalid");
            }
            seen.add(cleaned);
        }
        return new ArrayList<>(seen);
    }

    public String getProjectInstructionsFromStore(String ownerId, String projectId) {
        if (graphStore != null && ownerId != null && projectId != null) {
            StoreAccessContext access = StoreAccessContext.user(ownerId, "default", Set.of(), Set.of());
            var item = graphStore.get(projectInstructionsNamespace(projectId), "default", access);
            if (item.isPresent()) {
                Object val = item.get().value().get("instructions");
                if (val instanceof String s) {
                    return s;
                }
            }
        }
        ProjectEntity entity = projectMapper.selectById(projectId);
        return entity != null && entity.getDeletedAt() == null && ownerId != null
                && ownerId.equals(entity.getOwnerId())
                ? entity.getInstructions()
                : null;
    }

    private void syncProjectInstructionsToGraphStore(ProjectEntity entity) {
        if (graphStore == null || entity == null || entity.getId() == null || entity.getOwnerId() == null) {
            return;
        }
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("project_id", entity.getId());
        value.put("name", entity.getName() == null ? "" : entity.getName());
        value.put("instructions", entity.getInstructions() == null ? "" : entity.getInstructions());
        StoreAccessContext access = StoreAccessContext.user(entity.getOwnerId(), "default", Set.of(), Set.of());
        graphStore.put(
                projectInstructionsNamespace(entity.getId()),
                "default",
                value,
                Map.of("source", "project_instructions"),
                Map.of("owner_id", entity.getOwnerId()),
                access);
    }

    private void deleteProjectInstructionsFromGraphStore(String ownerId, String projectId) {
        if (graphStore == null || ownerId == null || projectId == null) {
            return;
        }
        StoreAccessContext access = StoreAccessContext.user(ownerId, "default", Set.of(), Set.of());
        graphStore.delete(projectInstructionsNamespace(projectId), "default", access);
    }

    private static List<String> projectInstructionsNamespace(String projectId) {
        return List.of("org", "default", "projects", projectId, "instructions");
    }

}
