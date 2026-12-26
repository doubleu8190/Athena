package com.athena.session.service;

import com.athena.session.entity.SessionEntity;
import com.athena.session.enums.SessionOrigin;
import com.athena.session.mapper.SessionMapper;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.util.Collection;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class SessionAccessService {

    private final SessionMapper sessionMapper;

    @Autowired
    public SessionAccessService(SessionMapper sessionMapper) {
        this.sessionMapper = sessionMapper;
    }

    public SessionEntity findById(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        return sessionMapper.selectById(sessionId);
    }

    @SuppressWarnings("null")
    public SessionEntity findVisibleSession(String sessionId, String ownerId) {
        if (sessionId == null || sessionId.isBlank() || ownerId == null || ownerId.isBlank()) {
            return null;
        }
        return sessionMapper.selectOne(
                new LambdaQueryWrapper<SessionEntity>()
                        .eq(SessionEntity::getId, sessionId)
                        .eq(SessionEntity::getOwnerId, ownerId)
                        .isNull(SessionEntity::getDeletedAt));
    }

    public SessionEntity requireVisibleSession(String sessionId, String ownerId) {
        SessionEntity session = findVisibleSession(sessionId, ownerId);
        if (session == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_not_found");
        }
        return session;
    }

    public SessionEntity lockActiveByIdAndOwnerForUpdate(String sessionId, String ownerId) {
        return sessionMapper.selectActiveByIdAndOwnerForUpdate(sessionId, ownerId);
    }

    public void insertSession(SessionEntity session) {
        sessionMapper.insert(session);
    }

    public int setTitleIfEmpty(String ownerId, String sessionId, String title) {
        return sessionMapper.setTitleIfEmpty(ownerId, sessionId, title);
    }

    @SuppressWarnings("null")
    public List<SessionEntity> listEvalSessionIdsByTrialIds(Collection<String> trialIds) {
        if (trialIds == null || trialIds.isEmpty()) {
            return List.of();
        }
        return sessionMapper.selectList(
                new LambdaQueryWrapper<SessionEntity>()
                        .select(SessionEntity::getId)
                        .eq(SessionEntity::getOrigin, SessionOrigin.EVAL)
                        .in(SessionEntity::getEvalTrialId, trialIds));
    }

    public boolean hasActiveSessionForProject(String ownerId, String projectId) {
        return sessionMapper.hasActiveSessionForProject(ownerId, projectId);
    }

    public List<String> selectActiveSessionIdsByProjectForUpdate(String ownerId, String projectId) {
        return sessionMapper.selectActiveSessionIdsByProjectForUpdate(ownerId, projectId);
    }

    public long countActiveRunsBySessionIds(List<String> sessionIds) {
        return sessionMapper.countActiveRunsBySessionIds(sessionIds);
    }

    public int detachProjectSessions(String ownerId, String projectId) {
        return sessionMapper.detachProjectSessions(ownerId, projectId);
    }
}
