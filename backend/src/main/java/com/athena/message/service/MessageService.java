package com.athena.message.service;

import com.athena.graph.checkpoint.entity.ThreadEntity;
import com.athena.graph.checkpoint.mapper.ThreadMapper;
import com.athena.graph.projection.ConversationMessageViewEntity;
import com.athena.graph.projection.ConversationMessageViewMapper;
import com.athena.graph.projection.RunStepMetricMapper;
import com.athena.message.model.MessageModels.ConversationMessageListResponse;
import com.athena.message.model.MessageModels.ConversationMessageResponse;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;

@Service
public class MessageService {

    public static final int MAX_PAGE_SIZE = 100;
    public static final int MAX_SESSION_ID_LENGTH = 64;
    public static final int MAX_VIEWER_ID_LENGTH = 128;

    private final ConversationMessageViewMapper messageViewMapper;
    private final ThreadMapper threadMapper;
    private final RunStepMetricMapper stepMetricMapper;
    private final SessionMapper sessionMapper;

    @Autowired
    public MessageService(
            ConversationMessageViewMapper messageViewMapper,
            ThreadMapper threadMapper,
            @Nullable RunStepMetricMapper stepMetricMapper,
            SessionMapper sessionMapper) {
        this.messageViewMapper = messageViewMapper;
        this.threadMapper = threadMapper;
        this.stepMetricMapper = stepMetricMapper;
        this.sessionMapper = sessionMapper;
    }

    public ConversationMessageListResponse listConversation(
            String sessionId, String viewerId, Long beforeSequence, int limit) {
        requireIdentifier(sessionId, "invalid_session_id", MAX_SESSION_ID_LENGTH);
        requireIdentifier(viewerId, "invalid_viewer_id", MAX_VIEWER_ID_LENGTH);
        if (limit < 1 || limit > MAX_PAGE_SIZE) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_pagination");
        }
        if (beforeSequence != null && beforeSequence < 1) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_before_sequence");
        }

        SessionEntity visibleSession = sessionMapper.selectOne(
                new LambdaQueryWrapper<SessionEntity>()
                        .eq(SessionEntity::getId, sessionId)
                        .eq(SessionEntity::getOwnerId, viewerId)
                        .isNull(SessionEntity::getDeletedAt));
        if (visibleSession == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_not_found");
        }

        ThreadEntity thread = threadMapper.selectBySessionId(sessionId);
        if (thread == null || thread.getActiveBranchId() == null) {
            return new ConversationMessageListResponse(List.of(), null);
        }

        List<ConversationMessageViewEntity> fetched = messageViewMapper.listAncestorChainMessagesDesc(
                thread.getId(), thread.getActiveBranchId(), beforeSequence, limit + 1);
        boolean hasMore = fetched.size() > limit;
        List<ConversationMessageViewEntity> pageRows = new ArrayList<>(hasMore ? fetched.subList(0, limit) : fetched);
        Long nextBeforeSequence = hasMore && !pageRows.isEmpty() ? pageRows.getLast().getSequence() : null;
        Collections.reverse(pageRows);

        Set<String> runsWithReasoning = loadReasoningRunIds(pageRows);
        List<ConversationMessageResponse> items = pageRows.stream()
                .map(row -> ConversationMessageResponse.fromView(
                        row,
                        "ASSISTANT".equalsIgnoreCase(row.getRole())
                                && runsWithReasoning.contains(row.getRunId())))
                .toList();
        return new ConversationMessageListResponse(items, nextBeforeSequence);
    }

    private Set<String> loadReasoningRunIds(List<ConversationMessageViewEntity> rows) {
        if (stepMetricMapper == null || rows.isEmpty()) {
            return Set.of();
        }
        List<String> runIds = rows.stream()
                .map(ConversationMessageViewEntity::getRunId)
                .filter(id -> id != null && !id.isBlank())
                .distinct()
                .toList();
        if (runIds.isEmpty()) {
            return Set.of();
        }
        List<String> matched = stepMetricMapper.listRunIdsWithReasoning(runIds);
        return matched == null || matched.isEmpty() ? Set.of() : new HashSet<>(matched);
    }

    private static void requireIdentifier(String value, String errorCode, int maxLength) {
        if (value == null || value.trim().isEmpty() || value.length() > maxLength) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, errorCode);
        }
    }
}
