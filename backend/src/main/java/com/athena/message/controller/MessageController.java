package com.athena.message.controller;

import com.athena.message.model.MessageModels.ConversationMessageListResponse;
import com.athena.security.model.AuthContext;
import com.athena.security.filter.AuthPrecheckFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import com.athena.message.service.MessageService;

/**
 * 会话消息历史只读 HTTP REST 接口（挂载于 /api/v1/sessions/{session_id}/messages）。
 */
@RestController
@RequestMapping("/api/v1/sessions")
@Validated
public class MessageController {

    private final MessageService messageService;

    public MessageController(MessageService messageService) {
        this.messageService = messageService;
    }

    @GetMapping("/{session_id}/messages")
    public ConversationMessageListResponse listMessages(
            @PathVariable("session_id") @Size(min = 1, max = 64) String sessionId,
            @RequestParam(name = "before_sequence", required = false) @Min(1) Long beforeSequence,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit,
            HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        return messageService.listConversation(
                sessionId, auth.user().id(), beforeSequence, limit);
    }
}
