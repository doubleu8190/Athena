package com.athena.session.service;

import com.athena.common.Ids;
import com.athena.project.entity.ProjectEntity;
import com.athena.project.mapper.ProjectMapper;
import com.athena.session.model.SessionModels.SessionCreateRequest;
import com.athena.session.model.SessionModels.SessionListResponse;
import com.athena.session.model.SessionModels.SessionResponse;
import com.athena.session.model.SessionModels.SessionUpdateRequest;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;

/**
 * 会话目录应用服务（对齐 Athena_v2 app/session/service.py & adapter/session/repository.py）。
 */
@Service
public class SessionService {

    public static final int MAX_SESSION_TITLE_LENGTH = 120;
    public static final int MAX_SESSION_ID_LENGTH = 64;
    public static final int MAX_PAGE_SIZE = 100;

    private final SessionMapper sessionMapper;
    private final ProjectMapper projectMapper;
    private final Clock clock;

    @Autowired
    public SessionService(SessionMapper sessionMapper, ProjectMapper projectMapper) {
        this(sessionMapper, projectMapper, Clock.systemUTC());
    }

    SessionService(SessionMapper sessionMapper, ProjectMapper projectMapper, Clock clock) {
        this.sessionMapper = sessionMapper;
        this.projectMapper = projectMapper;
        this.clock = clock;
    }

    /**
     * 创建未绑定或绑定到当前用户项目的会话。
     */
    @Transactional(rollbackFor = Exception.class)
    public SessionResponse create(String ownerId, SessionCreateRequest request) {
        String owner = requireOwnerId(ownerId);
        String title = request != null ? normalizeTitle(request.title()) : null;
        String projectId =
                request != null && request.projectId() != null
                        ? normalizeProjectId(request.projectId())
                        : null;

        if (projectId != null) {
            ProjectEntity project = projectMapper.selectActiveByIdAndOwnerForShare(projectId, owner);
            if (project == null) {
                throw new DomainException(HttpStatus.NOT_FOUND, "project_not_found");
            }
        }

        Instant now = clock.instant();
        SessionEntity entity = new SessionEntity();
        entity.setId(Ids.newId("sess"));
        entity.setOwnerId(owner);
        entity.setTitle(title);
        entity.setProjectId(projectId);
        entity.setLastMessageSequence(0L);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        entity.setDeletedTime(null);
        sessionMapper.insert(entity);
        return SessionResponse.fromEntity(entity);
    }

    /**
     * 读取当前用户可见的未删除会话。
     */
    public SessionResponse get(String ownerId, String sessionId) {
        String owner = requireOwnerId(ownerId);
        String sid = normalizeSessionId(sessionId);
        SessionEntity entity = sessionMapper.selectOne(
                new LambdaQueryWrapper<SessionEntity>()
                        .eq(SessionEntity::getId, sid)
                        .eq(SessionEntity::getOwnerId, owner)
                        .isNull(SessionEntity::getDeletedTime));
        if (entity == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_not_found");
        }
        return SessionResponse.fromEntity(entity);
    }

    /**
     * 分页读取当前用户的未删除会话，支持按项目过滤及标题关键字搜索。
     */
    public SessionListResponse list(
            String ownerId,
            int page,
            int pageSize,
            String projectId,
            boolean unbound,
            String q) {
        String owner = requireOwnerId(ownerId);
        if (page < 1 || pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_pagination");
        }
        if (projectId != null && unbound) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_session_filter");
        }
        String normalizedProjectId = null;
        if (projectId != null) {
            if (projectId.trim().isEmpty() || projectId.length() > MAX_SESSION_ID_LENGTH) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "invalid_session_filter");
            }
            normalizedProjectId = projectId;
        }
        String normalizedQuery = null;
        if (q != null) {
            if (q.length() > MAX_SESSION_TITLE_LENGTH) {
                throw new DomainException(
                        HttpStatus.UNPROCESSABLE_ENTITY, "invalid_session_filter");
            }
            String trimmed = q.trim();
            normalizedQuery = trimmed.isEmpty() ? null : trimmed;
        }

        LambdaQueryWrapper<SessionEntity> wrapper = new LambdaQueryWrapper<SessionEntity>()
                .eq(SessionEntity::getOwnerId, owner)
                .isNull(SessionEntity::getDeletedTime);
        if (normalizedProjectId != null) {
            wrapper.eq(SessionEntity::getProjectId, normalizedProjectId);
        }
        if (unbound) {
            wrapper.isNull(SessionEntity::getProjectId);
        }
        if (normalizedQuery != null) {
            String escaped = escapeLikePattern(normalizedQuery);
            wrapper.isNotNull(SessionEntity::getTitle)
                    .apply("title ILIKE {0} ESCAPE '\\'", "%" + escaped + "%");
        }
        wrapper.orderByDesc(SessionEntity::getUpdatedAt).orderByDesc(SessionEntity::getId);

        Page<SessionEntity> result = sessionMapper.selectPage(new Page<>(page, pageSize), wrapper);
        List<SessionResponse> items = result.getRecords().stream()
                .map(SessionResponse::fromEntity)
                .toList();
        return new SessionListResponse(items, result.getTotal(), page, pageSize);
    }

    /**
     * 修改会话标题或项目归属（存在活跃 Run 时禁止变更项目归属）。
     */
    @Transactional(rollbackFor = Exception.class)
    public SessionResponse update(
            String ownerId, String sessionId, SessionUpdateRequest request) {
        if (request == null || !request.hasAnyField()) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "session_update_invalid");
        }
        String owner = requireOwnerId(ownerId);
        String sid = normalizeSessionId(sessionId);

        SessionEntity existing = sessionMapper.selectActiveByIdAndOwnerForUpdate(sid, owner);
        if (existing == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_not_found");
        }

        boolean updateTitle = request.hasField("title");
        boolean updateProject = request.hasField("project_id");
        String normalizedTitle = updateTitle ? normalizeTitle(request.getTitle()) : null;
        String normalizedProjectId =
                updateProject && request.getProjectId() != null
                        ? normalizeProjectId(request.getProjectId())
                        : null;

        boolean titleChanged = updateTitle && !Objects.equals(normalizedTitle, existing.getTitle());
        boolean projectChanged =
                updateProject && !Objects.equals(normalizedProjectId, existing.getProjectId());
        if (!titleChanged && !projectChanged) {
            return SessionResponse.fromEntity(existing);
        }

        if (projectChanged) {
            // 在会话行锁内检查活跃 Run：执行中或等待中的 Run 未结束前禁止变更项目归属
            if (sessionMapper.countActiveRuns(sid) > 0) {
                throw new DomainException(HttpStatus.CONFLICT, "session_has_active_run");
            }
            if (normalizedProjectId != null) {
                ProjectEntity project =
                        projectMapper.selectActiveByIdAndOwnerForShare(normalizedProjectId, owner);
                if (project == null) {
                    throw new DomainException(HttpStatus.NOT_FOUND, "project_not_found");
                }
            }
            existing.setProjectId(normalizedProjectId);
        }
        if (titleChanged) {
            existing.setTitle(normalizedTitle);
        }

        Instant now = clock.instant();
        Instant nextUpdatedAt =
                existing.getUpdatedAt() != null && existing.getUpdatedAt().isAfter(now)
                        ? existing.getUpdatedAt()
                        : now;
        existing.setUpdatedAt(nextUpdatedAt);

        LambdaUpdateWrapper<SessionEntity> updateWrapper = new LambdaUpdateWrapper<SessionEntity>()
                .eq(SessionEntity::getId, sid)
                .eq(SessionEntity::getOwnerId, owner)
                .isNull(SessionEntity::getDeletedTime)
                .set(SessionEntity::getUpdatedAt, nextUpdatedAt);
        if (titleChanged) {
            updateWrapper.set(SessionEntity::getTitle, normalizedTitle);
        }
        if (projectChanged) {
            updateWrapper.set(SessionEntity::getProjectId, normalizedProjectId);
        }
        sessionMapper.update(null, updateWrapper);
        return SessionResponse.fromEntity(existing);
    }

    /**
     * 软删除会话（同用户重复删除保持幂等；存在活跃 Run 时拒绝）。
     */
    @Transactional(rollbackFor = Exception.class)
    public void delete(String ownerId, String sessionId) {
        String owner = requireOwnerId(ownerId);
        String sid = normalizeSessionId(sessionId);

        SessionEntity existing = sessionMapper.selectByIdAndOwnerForUpdate(sid, owner);
        if (existing == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_not_found");
        }
        if (existing.getDeletedTime() != null) {
            return;
        }
        if (sessionMapper.countActiveRuns(sid) > 0) {
            throw new DomainException(HttpStatus.CONFLICT, "session_has_active_run");
        }

        Instant now = clock.instant();
        Instant nextUpdatedAt =
                existing.getUpdatedAt() != null && existing.getUpdatedAt().isAfter(now)
                        ? existing.getUpdatedAt()
                        : now;
        sessionMapper.update(
                null,
                new LambdaUpdateWrapper<SessionEntity>()
                        .eq(SessionEntity::getId, sid)
                        .eq(SessionEntity::getOwnerId, owner)
                        .isNull(SessionEntity::getDeletedTime)
                        .set(SessionEntity::getDeletedTime, now)
                        .set(SessionEntity::getUpdatedAt, nextUpdatedAt));
    }

    private static String requireOwnerId(String ownerId) {
        if (ownerId == null || ownerId.trim().isEmpty()) {
            throw new IllegalArgumentException("owner_id_required");
        }
        return ownerId.trim();
    }

    private static String normalizeSessionId(String sessionId) {
        if (sessionId == null
                || sessionId.trim().isEmpty()
                || sessionId.length() > MAX_SESSION_ID_LENGTH) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_not_found");
        }
        return sessionId;
    }

    private static String normalizeProjectId(String projectId) {
        if (projectId == null
                || projectId.trim().isEmpty()
                || projectId.length() > MAX_SESSION_ID_LENGTH) {
            throw new DomainException(HttpStatus.NOT_FOUND, "project_not_found");
        }
        return projectId;
    }

    private static String normalizeTitle(String title) {
        if (title == null) {
            return null;
        }
        String normalized = title.trim();
        if (normalized.isEmpty()
                || normalized.length() > MAX_SESSION_TITLE_LENGTH
                || containsControlChar(normalized)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "session_title_invalid");
        }
        return normalized;
    }

    private static boolean containsControlChar(String value) {
        for (int i = 0; i < value.length(); i++) {
            int cp = value.codePointAt(i);
            if (Character.isSupplementaryCodePoint(cp)) {
                i++;
            }
            if (Character.getType(cp) == Character.CONTROL) {
                return true;
            }
        }
        return false;
    }

    private static String escapeLikePattern(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
