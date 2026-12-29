package com.athena.session.service;

import com.athena.common.CommonUtils;
import com.athena.common.Ids;
import com.athena.common.session.SessionThreadQueryPort;
import com.athena.common.session.SessionThreadQueryPort.InitializeWorkflowThreadCommand;
import com.athena.common.session.SessionThreadQueryPort.SessionThreadRef;
import com.athena.common.session.SessionThreadQueryPort.SessionWorkflowRef;
import com.athena.session.entity.SessionEntity;
import com.athena.session.enums.SessionOrigin;
import com.athena.session.mapper.SessionMapper;
import com.athena.session.model.SessionModels.SessionCreateRequest;
import com.athena.session.model.SessionModels.SessionListResponse;
import com.athena.session.model.SessionModels.SessionResponse;
import com.athena.session.model.SessionModels.SessionUpdateRequest;
import com.athena.session.model.SessionModels.SessionWorkflowSummary;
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
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 会话目录应用服务。
 */
@Service
public class SessionService {

    public static final int MAX_SESSION_TITLE_LENGTH = 120;
    public static final int MAX_SESSION_ID_LENGTH = 64;
    public static final int MAX_PAGE_SIZE = 100;

    private final SessionMapper sessionMapper;
    private final SessionThreadQueryPort threadQueryPort;
    private final Clock clock;

    @Autowired
    public SessionService(
            SessionMapper sessionMapper,
            SessionThreadQueryPort threadQueryPort,
            Clock clock) {
        this.sessionMapper = sessionMapper;
        this.threadQueryPort = threadQueryPort;
        this.clock = clock;
    }

    /**
     * 创建未绑定或绑定到当前用户项目的会话。
     */
    @Transactional(rollbackFor = Exception.class)
    public SessionResponse create(String ownerId, SessionCreateRequest request) {
        String owner = requireOwnerId(ownerId);
        String title = request != null ? normalizeTitle(request.title()) : null;
        String projectId = request != null && request.projectId() != null
                ? normalizeProjectId(request.projectId())
                : null;

        if (projectId != null) {
            ensureActiveProjectOwnedBy(projectId, owner);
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
        entity.setDeletedAt(null);
        entity.setOrigin(SessionOrigin.USER);
        sessionMapper.insert(entity);
        String graphVersionId = request != null && request.graphVersionId() != null
                && !request.graphVersionId().isBlank()
                ? request.graphVersionId().trim()
                : null;
        if (graphVersionId != null) {
            if (threadQueryPort == null) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_workflow_version");
            }
            SessionThreadRef thread = threadQueryPort.initializeWorkflowThread(
                    new InitializeWorkflowThreadCommand(entity.getId(), owner, graphVersionId, now));
            return SessionResponse.fromEntity(
                    entity,
                    thread.threadId(),
                    thread.activeBranchId(),
                    toWorkflowSummary(thread.workflow()));
        }
        return SessionResponse.fromEntity(entity);
    }

    /**
     * 读取当前用户可见的未删除会话。
     */
    @SuppressWarnings("null")
    public SessionResponse get(String ownerId, String sessionId) {
        String owner = requireOwnerId(ownerId);
        String sid = normalizeSessionId(sessionId);
        SessionEntity entity = sessionMapper.selectOne(
                new LambdaQueryWrapper<SessionEntity>()
                        .eq(SessionEntity::getId, sid)
                        .eq(SessionEntity::getOwnerId, owner)
                        .isNull(SessionEntity::getDeletedAt));
        if (entity == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_not_found");
        }
        return toSessionResponseWithThread(entity);
    }

    private SessionResponse toSessionResponseWithThread(SessionEntity entity) {
        String threadId = null;
        String activeBranchId = null;
        SessionWorkflowSummary workflow = null;
        if (threadQueryPort != null) {
            SessionThreadRef thread = threadQueryPort.findBySessionId(entity.getId()).orElse(null);
            if (thread != null) {
                threadId = thread.threadId();
                activeBranchId = thread.activeBranchId();
                workflow = toWorkflowSummary(thread.workflow());
            }
        }
        return SessionResponse.fromEntity(entity, threadId, activeBranchId, workflow);
    }

    @Nullable
    private static SessionWorkflowSummary toWorkflowSummary(@Nullable SessionWorkflowRef ref) {
        if (ref == null) {
            return null;
        }
        return new SessionWorkflowSummary(
                ref.graphId(), ref.graphVersionId(), ref.slug(), ref.name());
    }

    /**
     * 分页读取当前用户的未删除会话，支持按项目过滤及标题关键字搜索。
     */
    @SuppressWarnings("null")
    public SessionListResponse list(
            String ownerId,
            int page,
            int pageSize,
            String projectId,
            boolean unbound,
            String q) {
        String owner = requireOwnerId(ownerId);
        validatePagination(page, pageSize);
        if (projectId != null && unbound) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_session_filter");
        }
        String normalizedProjectId = normalizeFilterProjectId(projectId);
        String normalizedQuery = normalizeSearchQuery(q);

        LambdaQueryWrapper<SessionEntity> wrapper = new LambdaQueryWrapper<SessionEntity>()
                .eq(SessionEntity::getOwnerId, owner)
                .eq(SessionEntity::getOrigin, SessionOrigin.USER)
                .isNull(SessionEntity::getDeletedAt);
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
    @SuppressWarnings("null")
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

        boolean updateTitle = request.title() != null;
        boolean updateProject = request.projectId() != null;
        String normalizedTitle = updateTitle ? normalizeTitle(request.title().orElse(null)) : null;
        String normalizedProjectId = updateProject && request.projectId().isPresent()
                ? normalizeProjectId(request.projectId().get())
                : null;

        boolean titleChanged = updateTitle && !Objects.equals(normalizedTitle, existing.getTitle());
        boolean projectChanged = updateProject && !Objects.equals(normalizedProjectId, existing.getProjectId());
        if (!titleChanged && !projectChanged) {
            return toSessionResponseWithThread(existing);
        }

        if (projectChanged) {
            validateProjectChange(sid, owner, normalizedProjectId);
            existing.setProjectId(normalizedProjectId);
        }
        if (titleChanged) {
            existing.setTitle(normalizedTitle);
        }

        Instant nextUpdatedAt = resolveNextUpdatedAt(existing.getUpdatedAt(), clock.instant());
        existing.setUpdatedAt(nextUpdatedAt);

        LambdaUpdateWrapper<SessionEntity> updateWrapper = new LambdaUpdateWrapper<SessionEntity>()
                .eq(SessionEntity::getId, sid)
                .eq(SessionEntity::getOwnerId, owner)
                .isNull(SessionEntity::getDeletedAt)
                .set(SessionEntity::getUpdatedAt, nextUpdatedAt);
        if (titleChanged) {
            updateWrapper.set(SessionEntity::getTitle, normalizedTitle);
        }
        if (projectChanged) {
            updateWrapper.set(SessionEntity::getProjectId, normalizedProjectId);
        }
        sessionMapper.update(null, updateWrapper);
        return toSessionResponseWithThread(existing);
    }

    /**
     * 软删除会话（同用户重复删除保持幂等；存在活跃 Run 时拒绝）。
     */
    @SuppressWarnings("null")
    @Transactional(rollbackFor = Exception.class)
    public void delete(String ownerId, String sessionId) {
        String owner = requireOwnerId(ownerId);
        String sid = normalizeSessionId(sessionId);

        SessionEntity existing = sessionMapper.selectByIdAndOwnerForUpdate(sid, owner);
        if (existing == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_not_found");
        }
        if (existing.getDeletedAt() != null) {
            return;
        }
        if (sessionMapper.countActiveRuns(sid) > 0) {
            throw new DomainException(HttpStatus.CONFLICT, "session_has_active_run");
        }

        Instant now = clock.instant();
        Instant nextUpdatedAt = resolveNextUpdatedAt(existing.getUpdatedAt(), now);
        sessionMapper.update(
                null,
                new LambdaUpdateWrapper<SessionEntity>()
                        .eq(SessionEntity::getId, sid)
                        .eq(SessionEntity::getOwnerId, owner)
                        .isNull(SessionEntity::getDeletedAt)
                        .set(SessionEntity::getDeletedAt, now)
                        .set(SessionEntity::getUpdatedAt, nextUpdatedAt));
    }

    private void validateProjectChange(String sessionId, String owner, String targetProjectId) {
        // 在会话行锁内检查活跃 Run：执行中或等待中的 Run 未结束前禁止变更项目归属
        if (sessionMapper.countActiveRuns(sessionId) > 0) {
            throw new DomainException(HttpStatus.CONFLICT, "session_has_active_run");
        }
        if (targetProjectId != null) {
            ensureActiveProjectOwnedBy(targetProjectId, owner);
        }
    }

    private void ensureActiveProjectOwnedBy(String projectId, String owner) {
        String activeId = sessionMapper.selectActiveProjectIdForShare(projectId, owner);
        if (activeId == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "project_not_found");
        }
    }

    private static void validatePagination(int page, int pageSize) {
        if (page < 1 || pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_pagination");
        }
    }

    private static String normalizeFilterProjectId(String projectId) {
        return normalizeId(projectId, true, HttpStatus.UNPROCESSABLE_ENTITY, "invalid_session_filter");
    }

    private static String normalizeSearchQuery(String q) {
        if (q == null) {
            return null;
        }
        if (q.length() > MAX_SESSION_TITLE_LENGTH) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_session_filter");
        }
        String trimmed = q.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static Instant resolveNextUpdatedAt(Instant currentUpdatedAt, Instant now) {
        return currentUpdatedAt != null && currentUpdatedAt.isAfter(now) ? currentUpdatedAt : now;
    }

    private static String requireOwnerId(String ownerId) {
        if (ownerId == null || ownerId.trim().isEmpty()) {
            throw new IllegalArgumentException("owner_id_required");
        }
        return ownerId.trim();
    }

    private static String normalizeSessionId(String sessionId) {
        return normalizeId(sessionId, false, HttpStatus.NOT_FOUND, "session_not_found");
    }

    private static String normalizeProjectId(String projectId) {
        return normalizeId(projectId, false, HttpStatus.NOT_FOUND, "project_not_found");
    }

    private static String normalizeId(
            String id, boolean allowNull, HttpStatus status, String errorCode) {
        if (id == null) {
            if (allowNull) {
                return null;
            }
            throw new DomainException(status, errorCode);
        }
        if (id.trim().isEmpty() || id.length() > MAX_SESSION_ID_LENGTH) {
            throw new DomainException(status, errorCode);
        }
        return id;
    }

    private static String normalizeTitle(String title) {
        if (title == null) {
            return null;
        }
        String normalized = title.trim();
        if (normalized.isEmpty()
                || normalized.length() > MAX_SESSION_TITLE_LENGTH
                || CommonUtils.containsControlChar(normalized)) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "session_title_invalid");
        }
        return normalized;
    }


    private static String escapeLikePattern(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
