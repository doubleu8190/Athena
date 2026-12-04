package com.athena.run.controller;

import com.athena.run.model.RunModels.RunAnswerRequest;
import com.athena.run.model.RunModels.RunEventListResponse;
import com.athena.run.model.RunModels.RunListResponse;
import com.athena.run.model.RunModels.RunResponse;
import com.athena.run.model.RunModels.RunRetryRequest;
import com.athena.run.model.RunModels.RunSubmitRequest;
import com.athena.run.model.RunModels.RunToolApprovalRequest;
import com.athena.run.model.RunModels.RunToolCallDetailResponse;
import com.athena.run.model.RunModels.RunToolCallListResponse;
import com.athena.security.model.AuthContext;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.web.DomainException;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import com.athena.run.service.RunService;
import com.athena.run.service.RunReasoningService;
import com.athena.run.service.RunReasoningService.ReasoningPage;
import com.athena.run.service.RunStreamService;

/**
 * 异步 Run 生命周期、工具审批与 SSE 流式订阅 HTTP 控制器。
 */
@RestController
@RequestMapping("/api/v1/sessions/{session_id}/runs")
public class RunController {

    private final RunService runService;
    private final RunStreamService runStreamService;

    private final RunReasoningService reasoningService;

    public RunController(RunService runService, RunStreamService runStreamService,
            RunReasoningService reasoningService) {
        this.runService = runService;
        this.runStreamService = runStreamService;
        this.reasoningService = reasoningService;
    }

    @PostMapping("")
    public ResponseEntity<RunResponse> createRun(
            HttpServletRequest request,
            @PathVariable("session_id") String sessionId,
            @RequestBody RunSubmitRequest body) {
        AuthContext ctx = requireAuth(request);
        RunResponse created =
                runService.createRun(sessionId, ctx.user().id(), ctx.sessionId(), body);
        return ResponseEntity.created(
                        URI.create("/api/v1/sessions/" + sessionId + "/runs/" + created.id()))
                .body(created);
    }

    @GetMapping("")
    public RunListResponse listRuns(
            HttpServletRequest request,
            @PathVariable("session_id") String sessionId,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam(value = "limit", defaultValue = "20") int limit) {
        AuthContext ctx = requireAuth(request);
        return runService.listRuns(sessionId, ctx.user().id(), cursor, limit);
    }

    @GetMapping("/{run_id}")
    public RunResponse getRun(
            HttpServletRequest request,
            @PathVariable("session_id") String sessionId,
            @PathVariable("run_id") String runId) {
        AuthContext ctx = requireAuth(request);
        return runService.getRun(sessionId, ctx.user().id(), runId);
    }

    @GetMapping("/{run_id}/reasoning")
    public ReasoningPage listReasoning(
            HttpServletRequest request,
            @PathVariable("session_id") String sessionId,
            @PathVariable("run_id") String runId,
            @RequestParam(value = "after_round", defaultValue = "0") int afterRound,
            @RequestParam(value = "limit", defaultValue = "8") int limit) {
        AuthContext ctx = requireAuth(request);
        return reasoningService.listRounds(sessionId, ctx.user().id(), runId, afterRound, limit);
    }

    @PostMapping("/{run_id}/cancel")
    public RunResponse cancelRun(
            HttpServletRequest request,
            @PathVariable("session_id") String sessionId,
            @PathVariable("run_id") String runId) {
        AuthContext ctx = requireAuth(request);
        return runService.cancelRun(sessionId, ctx.user().id(), runId);
    }

    @PostMapping("/{run_id}/retry")
    public RunResponse retryRun(
            HttpServletRequest request,
            @PathVariable("session_id") String sessionId,
            @PathVariable("run_id") String runId,
            @RequestBody RunRetryRequest body) {
        AuthContext ctx = requireAuth(request);
        return runService.retryRun(sessionId, ctx.user().id(), runId, ctx.sessionId(), body);
    }

    @PostMapping("/{run_id}/input-requests/{input_request_id}/answer")
    public RunResponse answerInputRequest(
            HttpServletRequest request,
            @PathVariable("session_id") String sessionId,
            @PathVariable("run_id") String runId,
            @PathVariable("input_request_id") String inputRequestId,
            @RequestBody RunAnswerRequest body) {
        AuthContext ctx = requireAuth(request);
        return runService.answerInputRequest(
                sessionId, ctx.user().id(), runId, inputRequestId, body);
    }

    @GetMapping("/{run_id}/events")
    public RunEventListResponse listEvents(
            HttpServletRequest request,
            @PathVariable("session_id") String sessionId,
            @PathVariable("run_id") String runId,
            @RequestParam(value = "after_sequence", defaultValue = "0") long afterSequence,
            @RequestParam(value = "limit", defaultValue = "50") int limit) {
        AuthContext ctx = requireAuth(request);
        return runService.listEvents(sessionId, ctx.user().id(), runId, afterSequence, limit);
    }

    @GetMapping("/{run_id}/tool-calls")
    public RunToolCallListResponse listToolCalls(
            HttpServletRequest request,
            @PathVariable("session_id") String sessionId,
            @PathVariable("run_id") String runId,
            @RequestParam(value = "after_ordinal", defaultValue = "0") long afterOrdinal,
            @RequestParam(value = "limit", defaultValue = "50") int limit) {
        AuthContext ctx = requireAuth(request);
        return runService.listToolCalls(sessionId, ctx.user().id(), runId, afterOrdinal, limit);
    }

    @GetMapping("/{run_id}/tool-calls/{call_id}")
    public RunToolCallDetailResponse getToolCall(
            HttpServletRequest request,
            @PathVariable("session_id") String sessionId,
            @PathVariable("run_id") String runId,
            @PathVariable("call_id") String callId) {
        AuthContext ctx = requireAuth(request);
        return runService.getToolCall(sessionId, ctx.user().id(), runId, callId);
    }

    @PostMapping("/{run_id}/tool-calls/{call_id}/approval")
    public RunResponse approveOrRejectToolCall(
            HttpServletRequest request,
            @PathVariable("session_id") String sessionId,
            @PathVariable("run_id") String runId,
            @PathVariable("call_id") String callId,
            @RequestBody RunToolApprovalRequest body) {
        AuthContext ctx = requireAuth(request);
        return runService.approveOrRejectToolCall(
                sessionId, ctx.user().id(), runId, callId, body);
    }

    @GetMapping(value = "/{run_id}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> streamRun(
            HttpServletRequest request,
            @PathVariable("session_id") String sessionId,
            @PathVariable("run_id") String runId,
            @RequestParam(value = "after_seq", required = false) Long afterSeq,
            @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId) {
        AuthContext ctx = requireAuth(request);
        long resolvedAfterSeq = resolveAfterSeq(afterSeq, lastEventId);
        SseEmitter emitter = runStreamService.streamRun(sessionId, ctx.user().id(), runId, resolvedAfterSeq);
        HttpHeaders headers = new HttpHeaders();
        headers.setCacheControl("no-cache, no-transform");
        headers.set("X-Accel-Buffering", "no");
        return ResponseEntity.ok().headers(headers).body(emitter);
    }

    private static long resolveAfterSeq(Long afterSeq, String lastEventId) {
        if (afterSeq != null && afterSeq >= 0) {
            return afterSeq;
        }
        if (lastEventId != null && !lastEventId.isBlank()) {
            try {
                return Math.max(0L, Long.parseLong(lastEventId.trim()));
            } catch (NumberFormatException ignored) {
                return 0L;
            }
        }
        return 0L;
    }

    private static AuthContext requireAuth(HttpServletRequest request) {
        Object attr = request.getAttribute(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR);
        if (attr instanceof AuthContext ctx) {
            return ctx;
        }
        throw new DomainException(HttpStatus.UNAUTHORIZED, "not_authenticated");
    }
}
