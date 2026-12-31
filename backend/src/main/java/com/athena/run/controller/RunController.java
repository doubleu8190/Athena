package com.athena.run.controller;

import com.athena.run.model.RunModels.RunInterruptDecisionRequest;
import com.athena.run.model.RunModels.RunInterruptDecisionResponse;
import com.athena.run.model.RunModels.RunInterruptTarget;
import com.athena.run.model.RunModels.RunListQuery;
import com.athena.run.model.RunModels.RunListResponse;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunModels.RunRetryRequest;
import com.athena.run.model.RunModels.RunSubmitRequest;
import com.athena.run.model.RunModels.RunToolCallDetailResponse;
import com.athena.run.model.RunModels.RunToolCallListResponse;
import com.athena.run.service.RunReasoningService;
import com.athena.run.service.RunReasoningService.ReasoningPage;
import com.athena.run.service.RunService;
import com.athena.run.service.RunStreamService;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.net.URI;

/** 异步 Run 生命周期、工具调用查询与 SSE 流式订阅 HTTP 控制器。 */
@RestController
@RequestMapping("/api/v1/sessions/{session_id}/runs")
@Validated
public class RunController {

    private final RunService runService;
    private final RunStreamService runStreamService;

    private final RunReasoningService reasoningService;

    public RunController(
            RunService runService,
            RunStreamService runStreamService,
            RunReasoningService reasoningService) {
        this.runService = runService;
        this.runStreamService = runStreamService;
        this.reasoningService = reasoningService;
    }

    /**
     * 在指定会话及目标分支上创建新的异步 Run。
     *
     * @param request HTTP 请求上下文（用于提取认证主体）
     * @param sessionId 会话 ID
     * @param body 提交请求体；{@code branchId} 缺省时沿用当前活跃分支或自动创建主分支
     * @return 新建或幂等重放的 Run 响应（HTTP 201）
     * @throws com.athena.web.DomainException 会话或分支不存在（404）、分支已归档/存在活跃 Run/幂等键冲突（409）或入参非法（422）
     */
    @PostMapping("")
    public ResponseEntity<RunResponse> createRun(
            HttpServletRequest request,
            @PathVariable("session_id") String sessionId,
            @Valid @RequestBody RunSubmitRequest body) {
        AuthContext ctx = AuthPrecheckFilter.requireAuth(request);
        RunResponse created = runService.createRun(sessionId, ctx.user().id(), body);
        return ResponseEntity.created(
                        URI.create("/api/v1/sessions/" + sessionId + "/runs/" + created.id()))
                .body(created);
    }

    /**
     * 分页查询会话下的 Run 列表，默认按会话当前活跃分支过滤。
     *
     * @param request HTTP 请求上下文（用于提取认证主体）
     * @param sessionId 会话 ID
     * @param branchId 可选分支 ID；缺省时回退到会话对应线程的活跃分支
     * @param cursor 可选分页游标
     * @param limit 单页条数上限（默认 20）
     * @return Run 列表与下一页游标
     * @throws com.athena.web.DomainException 会话或指定分支不存在（404）、分页参数非法（422）
     */
    @GetMapping("")
    public RunListResponse listRuns(
            HttpServletRequest request,
            @PathVariable("session_id") String sessionId,
            @RequestParam(value = "branch_id", required = false) @Size(min = 1, max = 64)
                    String branchId,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "limit", defaultValue = "20") int limit) {
        AuthContext ctx = AuthPrecheckFilter.requireAuth(request);
        return runService.listRuns(
                new RunListQuery(sessionId, ctx.user().id(), branchId, cursor, limit));
    }

    @GetMapping("/{run_id}")
    public RunResponse getRun(
            HttpServletRequest request,
            @PathVariable("session_id") String sessionId,
            @PathVariable("run_id") String runId) {
        AuthContext ctx = AuthPrecheckFilter.requireAuth(request);
        return runService.getRun(sessionId, ctx.user().id(), runId);
    }

    @GetMapping("/{run_id}/reasoning")
    public ReasoningPage listReasoning(
            HttpServletRequest request,
            @PathVariable("session_id") String sessionId,
            @PathVariable("run_id") String runId,
            @RequestParam(value = "after_round", defaultValue = "0") int afterRound,
            @RequestParam(value = "limit", defaultValue = "8") int limit) {
        AuthContext ctx = AuthPrecheckFilter.requireAuth(request);
        return reasoningService.listRounds(sessionId, ctx.user().id(), runId, afterRound, limit);
    }

    @PostMapping("/{run_id}/cancel")
    public RunResponse cancelRun(
            HttpServletRequest request,
            @PathVariable("session_id") String sessionId,
            @PathVariable("run_id") String runId) {
        AuthContext ctx = AuthPrecheckFilter.requireAuth(request);
        return runService.cancelRun(sessionId, ctx.user().id(), runId);
    }

    @PostMapping("/{run_id}/retry")
    public RunResponse retryRun(
            HttpServletRequest request,
            @PathVariable("session_id") String sessionId,
            @PathVariable("run_id") String runId,
            @RequestBody RunRetryRequest body) {
        AuthContext ctx = AuthPrecheckFilter.requireAuth(request);
        return runService.retryRun(sessionId, ctx.user().id(), runId, body);
    }

    @GetMapping("/{run_id}/tool-calls")
    public RunToolCallListResponse listToolCalls(
            HttpServletRequest request,
            @PathVariable("session_id") String sessionId,
            @PathVariable("run_id") String runId,
            @RequestParam(value = "after_ordinal", defaultValue = "-1") long afterOrdinal,
            @RequestParam(value = "limit", defaultValue = "50") int limit) {
        AuthContext ctx = AuthPrecheckFilter.requireAuth(request);
        return runService.listToolCalls(sessionId, ctx.user().id(), runId, afterOrdinal, limit);
    }

    @GetMapping("/{run_id}/tool-calls/{call_id}")
    public RunToolCallDetailResponse getToolCall(
            HttpServletRequest request,
            @PathVariable("session_id") String sessionId,
            @PathVariable("run_id") String runId,
            @PathVariable("call_id") String callId) {
        AuthContext ctx = AuthPrecheckFilter.requireAuth(request);
        return runService.getToolCall(sessionId, ctx.user().id(), runId, callId);
    }

    /**
     * 提交单条中断审批票据的决策（批准、改参批准或驳回）。
     *
     * @param request 当前 HTTP 请求
     * @param sessionId 会话标识
     * @param runId 运行标识
     * @param ticketId 中断票据标识
     * @param body 审批决策请求体
     * @return 审批结果及当前 Run 状态
     */
    @PostMapping("/{run_id}/interrupts/{ticket_id}/decision")
    public RunInterruptDecisionResponse submitInterruptDecision(
            HttpServletRequest request,
            @PathVariable("session_id") String sessionId,
            @PathVariable("run_id") String runId,
            @PathVariable("ticket_id") String ticketId,
            @RequestBody @Valid RunInterruptDecisionRequest body) {
        AuthContext ctx = AuthPrecheckFilter.requireAuth(request);
        return runService.submitInterruptDecision(
                new RunInterruptTarget(sessionId, ctx.user().id(), runId, ticketId), body);
    }

    @GetMapping(value = "/{run_id}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> streamRun(
            HttpServletRequest request,
            @PathVariable("session_id") String sessionId,
            @PathVariable("run_id") String runId,
            @RequestParam(value = "after_cursor", required = false) String afterCursor,
            @RequestParam(value = "modes", required = false) String modes,
            @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId) {
        AuthContext ctx = AuthPrecheckFilter.requireAuth(request);
        String resumeCursor = resolveResumeCursor(afterCursor, lastEventId);
        SseEmitter emitter =
                runStreamService.streamRun(
                        sessionId,
                        ctx.user().id(),
                        runId,
                        resumeCursor,
                        modes,
                        ctx.user().role() == com.athena.security.enums.UserRole.SUPER_ADMIN);
        HttpHeaders headers = new HttpHeaders();
        headers.setCacheControl("no-cache, no-transform");
        headers.set("X-Accel-Buffering", "no");
        return ResponseEntity.ok().headers(headers).body(emitter);
    }

    private static String resolveResumeCursor(String afterCursor, String lastEventId) {
        if (afterCursor != null && !afterCursor.isBlank()) {
            return afterCursor.trim();
        }
        if (lastEventId != null && !lastEventId.isBlank()) {
            return lastEventId.trim();
        }
        return null;
    }
}
