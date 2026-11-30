package com.athena.project.service;

import com.athena.common.Ids;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.athena.project.entity.ProjectEntity;
import com.athena.project.mapper.ProjectMapper;

/**
 * 项目目录应用服务（对齐 Athena_v2 app/project/service.py & adapter/project/repository.py）。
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

    @Autowired
    public ProjectService(ProjectMapper projectMapper, SessionMapper sessionMapper) {
        this(projectMapper, sessionMapper, Clock.systemUTC());
    }

    ProjectService(ProjectMapper projectMapper, SessionMapper sessionMapper, Clock clock) {
        this.projectMapper = projectMapper;
        this.sessionMapper = sessionMapper;
        this.clock = clock;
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
        entity.setDeletedTime(null);
        projectMapper.insert(entity);
        return ProjectResponse.fromEntity(entity);
    }

    /**
     * 读取当前用户的未删除项目。
     */
    public ProjectResponse get(String ownerId, String projectId) {
        String owner = requireOwnerId(ownerId);
        ProjectEntity entity = projectMapper.selectOne(
                new LambdaQueryWrapper<ProjectEntity>()
                        .eq(ProjectEntity::getId, projectId)
                        .eq(ProjectEntity::getOwnerId, owner)
                        .isNull(ProjectEntity::getDeletedTime));
        if (entity == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "project_not_found");
        }
        return ProjectResponse.fromEntity(entity);
    }

    /**
     * 分页读取当前用户的未删除项目（按 updated_at DESC, id DESC 排序）。
     */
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
                        .isNull(ProjectEntity::getDeletedTime)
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
        boolean updateName = request.hasField("name");
        boolean updateDescription = request.hasField("description");
        boolean updateInstructions = request.hasField("instructions");
        boolean updateDefaultSkills = request.hasField("default_skill_ids");

        String normalizedName = updateName ? normalizeName(request.getName()) : null;
        String normalizedDescription =
                updateDescription ? normalizeDescription(request.getDescription()) : null;
        String normalizedInstructions =
                updateInstructions ? normalizeInstructions(request.getInstructions()) : null;
        List<String> normalizedSkills =
                updateDefaultSkills ? normalizeDefaultSkillIds(request.getDefaultSkillIds()) : null;

        ProjectEntity existing = projectMapper.selectByIdAndOwnerForUpdate(projectId, owner);
        if (existing == null || existing.getDeletedTime() != null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "project_not_found");
        }

        Instant now = clock.instant();
        LambdaUpdateWrapper<ProjectEntity> updateWrapper = new LambdaUpdateWrapper<ProjectEntity>()
                .eq(ProjectEntity::getId, projectId)
                .eq(ProjectEntity::getOwnerId, owner)
                .isNull(ProjectEntity::getDeletedTime)
                .set(ProjectEntity::getUpdatedAt, now);
        if (updateName) {
            updateWrapper.set(ProjectEntity::getName, normalizedName);
            existing.setName(normalizedName);
        }
        if (updateDescription) {
            updateWrapper.set(ProjectEntity::getDescription, normalizedDescription);
            existing.setDescription(normalizedDescription);
        }
        if (updateInstructions) {
            updateWrapper.set(ProjectEntity::getInstructions, normalizedInstructions);
            existing.setInstructions(normalizedInstructions);
        }
        if (updateDefaultSkills) {
            updateWrapper.set(ProjectEntity::getDefaultSkillIds, normalizedSkills);
            existing.setDefaultSkillIds(normalizedSkills);
        }
        existing.setUpdatedAt(now);
        projectMapper.update(null, updateWrapper);
        return ProjectResponse.fromEntity(existing);
    }

    /**
     * 软删除项目；detachSessions=true 时在事务内检查无活跃 Run 后解绑关联会话，否则存在会话返回 409。
     */
    @Transactional(rollbackFor = Exception.class)
    public void delete(String ownerId, String projectId, boolean detachSessions) {
        String owner = requireOwnerId(ownerId);
        ProjectEntity locked = projectMapper.selectByIdAndOwnerForUpdate(projectId, owner);
        if (locked == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "project_not_found");
        }
        if (locked.getDeletedTime() != null) {
            // 重复软删除保持幂等
            return;
        }

        if (detachSessions) {
            // 锁定该项目下全部未删除会话，确保检查活跃 Run 与解绑在同一事务内原子完成
            List<String> boundSessionIds =
                    sessionMapper.selectActiveSessionIdsByProjectForUpdate(owner, projectId);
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

        // 清理项目与知识库绑定后执行软删除
        projectMapper.deleteProjectKnowledgeBindings(projectId, owner);
        Instant now = clock.instant();
        projectMapper.update(
                null,
                new LambdaUpdateWrapper<ProjectEntity>()
                        .eq(ProjectEntity::getId, projectId)
                        .eq(ProjectEntity::getOwnerId, owner)
                        .isNull(ProjectEntity::getDeletedTime)
                        .set(ProjectEntity::getDeletedTime, now)
                        .set(ProjectEntity::getUpdatedAt, now));
    }

    private static String requireOwnerId(String ownerId) {
        if (ownerId == null || ownerId.trim().isEmpty()) {
            throw new IllegalArgumentException("owner_id_required");
        }
        return ownerId.trim();
    }

    private static String normalizeName(String name) {
        if (name == null || containsControlChar(name, false)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "project_name_invalid");
        }
        String normalized = name.trim();
        if (normalized.isEmpty() || normalized.length() > MAX_PROJECT_NAME_LENGTH) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "project_name_invalid");
        }
        return normalized;
    }

    private static String normalizeDescription(String description) {
        if (description == null) {
            return null;
        }
        if (containsControlChar(description, false)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "project_description_invalid");
        }
        String normalized = description.trim();
        if (normalized.isEmpty()) {
            return null;
        }
        if (normalized.length() > MAX_PROJECT_DESCRIPTION_LENGTH) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "project_description_invalid");
        }
        return normalized;
    }

    private static String normalizeInstructions(String instructions) {
        if (instructions == null) {
            return null;
        }
        if (containsControlChar(instructions, true)) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "project_instructions_invalid");
        }
        String normalized = instructions.trim();
        if (normalized.isEmpty()) {
            return null;
        }
        if (normalized.length() > MAX_PROJECT_INSTRUCTIONS_LENGTH) {
            throw new DomainException(
                    HttpStatus.UNPROCESSABLE_ENTITY, "project_instructions_invalid");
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
            if (item == null || containsControlChar(item, false)) {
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

    private static boolean containsControlChar(String value, boolean allowWhitespaceControls) {
        for (int i = 0; i < value.length(); i++) {
            int cp = value.codePointAt(i);
            if (Character.isSupplementaryCodePoint(cp)) {
                i++;
            }
            if (Character.getType(cp) == Character.CONTROL) {
                if (allowWhitespaceControls && (cp == '\n' || cp == '\r' || cp == '\t')) {
                    continue;
                }
                return true;
            }
        }
        return false;
    }
}
