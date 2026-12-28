package com.athena.message.service;

import com.athena.graph.checkpoint.entity.ThreadEntity;
import com.athena.graph.checkpoint.mapper.ThreadBranchMapper;
import com.athena.graph.checkpoint.mapper.ThreadMapper;
import com.athena.graph.projection.ConversationMessageViewEntity;
import com.athena.graph.projection.ConversationMessageViewMapper;
import com.athena.graph.projection.RunStepMetricMapper;
import com.athena.message.model.MessageModels.ConversationMessageListResponse;
import com.athena.message.model.MessageModels.ConversationMessageResponse;
import com.athena.session.service.SessionAccessService;
import com.athena.web.DomainException;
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
    private static final String ERROR_BRANCH_NOT_FOUND = "branch_not_found";

    /**
     * 按会话与可选分支分页查询对话消息的参数对象。
     */
    public record ConversationListQuery(
            String sessionId,
            String viewerId,
            @Nullable String branchId,
            @Nullable Long beforeSequence,
            int limit) {
    }

    private final ConversationMessageViewMapper messageViewMapper;
    private final ThreadMapper threadMapper;
    private final ThreadBranchMapper threadBranchMapper;
    private final RunStepMetricMapper stepMetricMapper;
    private final SessionAccessService sessionAccessService;

    @Autowired
    public MessageService(
            ConversationMessageViewMapper messageViewMapper,
            ThreadMapper threadMapper,
            ThreadBranchMapper threadBranchMapper,
            RunStepMetricMapper stepMetricMapper,
            SessionAccessService sessionAccessService) {
        this.messageViewMapper = messageViewMapper;
        this.threadMapper = threadMapper;
        this.threadBranchMapper = threadBranchMapper;
        this.stepMetricMapper = stepMetricMapper;
        this.sessionAccessService = sessionAccessService;
    }

    public ConversationMessageListResponse listConversation(
            String sessionId, String viewerId, @Nullable Long beforeSequence, int limit) {
        return listConversation(new ConversationListQuery(sessionId, viewerId, null, beforeSequence, limit));
    }

    public ConversationMessageListResponse listConversation(ConversationListQuery query) {
        requireIdentifier(query.sessionId(), "invalid_session_id", MAX_SESSION_ID_LENGTH);
        requireIdentifier(query.viewerId(), "invalid_viewer_id", MAX_VIEWER_ID_LENGTH);
        int limit = query.limit();
        if (limit < 1 || limit > MAX_PAGE_SIZE) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_pagination");
        }
        if (query.beforeSequence() != null && query.beforeSequence() < 1) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "invalid_before_sequence");
        }

        sessionAccessService.requireVisibleSession(query.sessionId(), query.viewerId());

        ThreadEntity thread = threadMapper.selectBySessionId(query.sessionId());
        String effectiveBranchId;
        if (query.branchId() != null && !query.branchId().isBlank()) {
            String trimmedBranchId = query.branchId().trim();
            if (thread == null
                    || threadBranchMapper.selectByIdAndThread(trimmedBranchId, thread.getId()) == null) {
                throw new DomainException(HttpStatus.NOT_FOUND, ERROR_BRANCH_NOT_FOUND);
            }
            effectiveBranchId = trimmedBranchId;
        } else {
            if (thread == null || thread.getActiveBranchId() == null) {
                return new ConversationMessageListResponse(List.of(), null);
            }
            effectiveBranchId = thread.getActiveBranchId();
        }

        List<ConversationMessageViewEntity> fetched = messageViewMapper.listAncestorChainMessagesDesc(
                thread.getId(), effectiveBranchId, query.beforeSequence(), limit + 1);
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
        if (rows.isEmpty()) {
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
