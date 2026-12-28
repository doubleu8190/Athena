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
import com.athena.message.service.MessageService.ConversationListQuery;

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

    /**
     * 按会话与可选分支分页查询对话消息历史（按序号升序返回当前页）。
     *
     * @param sessionId 会话 ID
     * @param branchId 可选分支 ID；缺省时回退到会话对应线程的活跃分支
     * @param beforeSequence 可选游标序号，仅返回序号小于该值的历史消息
     * @param limit 单页条数上限（默认 20，最大 100）
     * @param request HTTP 请求上下文（用于提取认证主体）
     * @return 当前页消息列表与下一页游标序号
     * @throws com.athena.web.DomainException 会话或指定分支不存在（404）、分页或标识参数非法（422）
     */
    @GetMapping("/{session_id}/messages")
    public ConversationMessageListResponse listMessages(
            @PathVariable("session_id") @Size(min = 1, max = 64) String sessionId,
            @RequestParam(name = "branch_id", required = false) @Size(min = 1, max = 64) String branchId,
            @RequestParam(name = "before_sequence", required = false) @Min(1) Long beforeSequence,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit,
            HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        return messageService.listConversation(
                new ConversationListQuery(sessionId, auth.user().id(), branchId, beforeSequence, limit));
    }
}
