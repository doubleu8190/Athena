package com.athena.knowledge.controller;

import com.athena.knowledge.service.RagGraphExecutionService;
import com.athena.knowledge.service.RagGraphModels.RagExecuteRequest;
import com.athena.knowledge.service.RagGraphModels.RagExecuteResponse;
import com.athena.security.enums.UserRole;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 管理员声明式 RAG 图直测与评测执行端点。
 */
@RestController
@RequestMapping("/api/v1/admin/graphs/rag")
public class AdminRagEvalController {

    private final RagGraphExecutionService ragGraphExecutionService;

    public AdminRagEvalController(RagGraphExecutionService ragGraphExecutionService) {
        this.ragGraphExecutionService = ragGraphExecutionService;
    }

    /**
     * 以超级管理员身份执行指定或默认的声明式 RAG 图并返回诊断轨迹。
     *
     * @param request 当前 HTTP 请求（需携带已认证管理员上下文）
     * @param traceparent 可选的 W3C Trace Context 请求头，用于关联评测链路
     * @param body RAG 图执行参数（含查询文本、可选知识库范围与检索选项）
     * @return 执行结果、语料指纹、最终输出与各节点诊断轨迹
     * @throws DomainException 非超级管理员返回 403（{@code super_admin_required}），参数缺失或越界返回 422（{@code
     *     user_query_required} / {@code model_profile_id_required}），并发饱和返回 429（{@code
     *     rag_execution_busy}），执行超时返回 504（{@code rag_execution_timeout}）
     */
    @PostMapping("/execute")
    public RagExecuteResponse execute(
            HttpServletRequest request,
            @RequestHeader(value = "traceparent", required = false) @Nullable String traceparent,
            @Valid @RequestBody RagExecuteRequest body) {
        AuthContext ctx = AuthPrecheckFilter.requireAuth(request);
        if (ctx.user().role() != UserRole.SUPER_ADMIN) {
            throw new DomainException(HttpStatus.FORBIDDEN, "super_admin_required");
        }
        return ragGraphExecutionService.execute(ctx, traceparent, body);
    }
}
