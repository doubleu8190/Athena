package com.athena.message.service;

import com.athena.message.model.MessageModels.ConversationMessageListResponse;
import com.athena.message.model.MessageModels.ConversationMessageResponse;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.web.DomainException;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.mapper.ConversationMessageMapper;

/**
 * 会话消息历史只读查询应用服务（对齐 Athena_v2 app/message/service.py）。
 */
@Service
public class MessageService {

    public static final int MAX_PAGE_SIZE = 100;
    public static final int MAX_SESSION_ID_LENGTH = 64;
    public static final int MAX_VIEWER_ID_LENGTH = 128;

    private final ConversationMessageMapper conversationMessageMapper;
    private final SessionMapper sessionMapper;

    public MessageService(
            ConversationMessageMapper conversationMessageMapper, SessionMapper sessionMapper) {
        this.conversationMessageMapper = conversationMessageMapper;
        this.sessionMapper = sessionMapper;
    }

    /**
     * 按所有者隔离分页读取主 Run 对话历史（不返回内部执行轨迹与 metadata）。
     */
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
                        .isNull(SessionEntity::getDeletedTime));
        if (visibleSession == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "session_not_found");
        }

        List<ConversationMessageEntity> fetched =
                conversationMessageMapper.listMainRunMessages(sessionId, beforeSequence, limit + 1);
        boolean hasMore = fetched.size() > limit;
        List<ConversationMessageEntity> pageRows =
                new ArrayList<>(hasMore ? fetched.subList(0, limit) : fetched);
        Long nextBeforeSequence =
                hasMore && !pageRows.isEmpty() ? pageRows.getLast().getSequence() : null;
        // 查询为 sequence DESC，返回给前端时反转为正序时间线
        Collections.reverse(pageRows);

        List<ConversationMessageResponse> items = pageRows.stream()
                .map(ConversationMessageResponse::fromEntity)
                .toList();
        return new ConversationMessageListResponse(items, nextBeforeSequence);
    }

    private static void requireIdentifier(String value, String errorCode, int maxLength) {
        if (value == null || value.trim().isEmpty() || value.length() > maxLength) {
            throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, errorCode);
        }
    }
}
