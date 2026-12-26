package com.athena.graph.controller;

import com.athena.common.Ids;
import com.athena.graph.checkpoint.model.GraphRunUsage;
import com.athena.graph.checkpoint.entity.GraphRunEntity;
import com.athena.graph.checkpoint.entity.ThreadBranchEntity;
import com.athena.graph.checkpoint.entity.ThreadEntity;
import com.athena.graph.checkpoint.enums.GraphRunStatus;
import com.athena.graph.checkpoint.enums.GraphRunTriggerType;
import com.athena.graph.checkpoint.mapper.GraphRunMapper;
import com.athena.graph.checkpoint.mapper.ThreadBranchMapper;
import com.athena.graph.checkpoint.mapper.ThreadMapper;
import com.athena.graph.timetravel.ForkReason;
import com.athena.graph.timetravel.TimeTravelModels.ActivateBranchResponse;
import com.athena.graph.timetravel.TimeTravelModels.BranchMessagesResponse;
import com.athena.graph.timetravel.TimeTravelModels.BranchTreeResponse;
import com.athena.graph.timetravel.TimeTravelModels.ForkRequest;
import com.athena.graph.timetravel.TimeTravelModels.ForkResult;
import com.athena.graph.timetravel.TimeTravelService;
import com.athena.security.enums.UserRole;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/threads")
public class ThreadBranchController {

    private final TimeTravelService timeTravelService;
    private final ThreadMapper threadMapper;
    private final ThreadBranchMapper threadBranchMapper;
    private final GraphRunMapper graphRunMapper;

    public ThreadBranchController(
            TimeTravelService timeTravelService,
            ThreadMapper threadMapper,
            ThreadBranchMapper threadBranchMapper,
            GraphRunMapper graphRunMapper) {
        this.timeTravelService = timeTravelService;
        this.threadMapper = threadMapper;
        this.threadBranchMapper = threadBranchMapper;
        this.graphRunMapper = graphRunMapper;
    }

    public record ThreadForkHttpRequest(
            @JsonProperty("target_checkpoint_id") String targetCheckpointId,
            @JsonProperty("source_branch_id") String sourceBranchId,
            @JsonProperty("branch_name") String branchName,
            @JsonProperty("fork_reason") String forkReason,
            @JsonProperty("state_patch") Map<String, Object> statePatch,
            @JsonProperty("override_model_profile_id") String overrideModelProfileId,
            @JsonProperty("override_graph_version_id") String overrideGraphVersionId,
            @JsonProperty("override_prompt_version_id") String overridePromptVersionId,
            @JsonProperty("confirm_graph_migration") Boolean confirmGraphMigration,
            @JsonProperty("resume_immediately") Boolean resumeImmediately,
            @JsonProperty("new_user_input") Map<String, Object> newUserInput,
            @JsonProperty("activate_branch") Boolean activateBranch,
            @JsonProperty("eval_trial_id") String evalTrialId,
            @JsonProperty("metadata") Map<String, Object> metadata) {
    }

    public record ThreadRunHttpRequest(
            @JsonProperty("branch_id") String branchId,
            @JsonProperty("model_profile_id") String modelProfileId,
            @JsonProperty("user_text") String userText,
            @JsonProperty("trigger_type") String triggerType,
            @JsonProperty("resume_payloads") Map<String, Object> resumePayloads,
            @JsonProperty("interrupt_namespaces") Map<String, String> interruptNamespaces,
            @JsonProperty("base_checkpoint_id") String baseCheckpointId,
            @JsonProperty("checkpoint_ns") String checkpointNs,
            @JsonProperty("metadata") Map<String, Object> metadata) {
    }

    public record ThreadRunHttpResponse(
            @JsonProperty("id") String id,
            @JsonProperty("thread_id") String threadId,
            @JsonProperty("branch_id") String branchId,
            @JsonProperty("status") String status,
            @JsonProperty("base_checkpoint_id") String baseCheckpointId,
            @JsonProperty("created_at") Instant createdAt) {
    }

    @GetMapping("/by-session/{session_id}/branches")
    public BranchTreeResponse listBranchesBySession(
            HttpServletRequest request,
            @PathVariable("session_id") String sessionId) {
        AuthContext ctx = AuthPrecheckFilter.requireAuth(request);
        boolean isSuperAdmin = ctx.user().role() == UserRole.SUPER_ADMIN;
        ThreadEntity thread = threadMapper.selectBySessionId(sessionId);
        if (thread == null || (!isSuperAdmin && !thread.getOwnerId().equals(ctx.user().id()))) {
            return new BranchTreeResponse(null, null, java.util.List.of());
        }
        return timeTravelService.listBranches(thread.getId(), ctx.user().id(), isSuperAdmin);
    }

    @GetMapping("/{thread_id}/branches")
    public BranchTreeResponse listBranches(
            HttpServletRequest request,
            @PathVariable("thread_id") String threadId) {
        AuthContext ctx = AuthPrecheckFilter.requireAuth(request);
        boolean isSuperAdmin = ctx.user().role() == UserRole.SUPER_ADMIN;
        return timeTravelService.listBranches(threadId, ctx.user().id(), isSuperAdmin);
    }

    @PostMapping("/{thread_id}/branches/{branch_id}/activate")
    public ActivateBranchResponse activateBranch(
            HttpServletRequest request,
            @PathVariable("thread_id") String threadId,
            @PathVariable("branch_id") String branchId) {
        AuthContext ctx = AuthPrecheckFilter.requireAuth(request);
        boolean isSuperAdmin = ctx.user().role() == UserRole.SUPER_ADMIN;
        return timeTravelService.activateBranch(threadId, branchId, ctx.user().id(), isSuperAdmin);
    }

    @GetMapping("/{thread_id}/branches/{branch_id}/messages")
    public BranchMessagesResponse listBranchMessages(
            HttpServletRequest request,
            @PathVariable("thread_id") String threadId,
            @PathVariable("branch_id") String branchId) {
        AuthContext ctx = AuthPrecheckFilter.requireAuth(request);
        boolean isSuperAdmin = ctx.user().role() == UserRole.SUPER_ADMIN;
        return timeTravelService.listBranchMessages(threadId, branchId, ctx.user().id(), isSuperAdmin);
    }

    @PostMapping("/{thread_id}/fork")
    public ResponseEntity<ForkResult> forkThread(
            HttpServletRequest request,
            @PathVariable("thread_id") String threadId,
            @RequestBody ThreadForkHttpRequest body) {
        AuthContext ctx = AuthPrecheckFilter.requireAuth(request);
        boolean isSuperAdmin = ctx.user().role() == UserRole.SUPER_ADMIN;
        ForkReason reason = ForkReason.fromValue(body.forkReason(), ForkReason.USER_RETRY);
        boolean resumeImmediately = body.resumeImmediately() == null || body.resumeImmediately();
        boolean activateBranch = body.activateBranch() == null || body.activateBranch();
        ForkResult result = timeTravelService.forkAndResume(
                ctx.user().id(),
                isSuperAdmin,
                new ForkRequest(
                        threadId,
                        body.targetCheckpointId(),
                        body.sourceBranchId(),
                        body.branchName(),
                        reason,
                        body.statePatch(),
                        body.overrideModelProfileId(),
                        body.overrideGraphVersionId(),
                        resumeImmediately,
                        body.newUserInput(),
                        activateBranch,
                        body.evalTrialId(),
                        body.metadata(),
                        "",
                        body.overridePromptVersionId(),
                        Boolean.TRUE.equals(body.confirmGraphMigration())));
        return ResponseEntity.status(HttpStatus.CREATED).body(result);
    }

    @PostMapping("/{thread_id}/runs")
    @Transactional(rollbackFor = Exception.class)
    public ResponseEntity<ThreadRunHttpResponse> createThreadRun(
            HttpServletRequest request,
            @PathVariable("thread_id") String threadId,
            @RequestBody ThreadRunHttpRequest body) {
        AuthContext ctx = AuthPrecheckFilter.requireAuth(request);
        boolean isSuperAdmin = ctx.user().role() == UserRole.SUPER_ADMIN;
        ThreadEntity thread = requireVisibleThread(threadId, ctx.user().id(), isSuperAdmin);
        ThreadBranchEntity branch = requireRunnableBranch(thread, body.branchId());
        GraphRunEntity run = insertQueuedUserRun(thread, branch, body);
        return ResponseEntity.created(
                URI.create("/api/v1/threads/" + thread.getId() + "/runs/" + run.getId()))
                .body(new ThreadRunHttpResponse(
                        run.getId(),
                        run.getThreadId(),
                        run.getBranchId(),
                        run.getStatus().value(),
                        run.getBaseCheckpointId(),
                        run.getCreatedAt()));
    }

    private ThreadEntity requireVisibleThread(String threadId, String actorId, boolean isSuperAdmin) {
        ThreadEntity thread = threadMapper.selectById(threadId);
        if (thread == null || (!isSuperAdmin && !thread.getOwnerId().equals(actorId))) {
            throw new DomainException(HttpStatus.NOT_FOUND, "thread_not_found");
        }
        return thread;
    }

    private ThreadBranchEntity requireRunnableBranch(ThreadEntity thread, String requestedBranchId) {
        String branchId = requestedBranchId != null && !requestedBranchId.isBlank()
                ? requestedBranchId.trim()
                : thread.getActiveBranchId();
        if (branchId == null || branchId.isBlank()) {
            throw new DomainException(HttpStatus.CONFLICT, "thread_has_no_active_branch");
        }
        ThreadBranchEntity branch = threadBranchMapper.selectByIdAndThread(branchId, thread.getId());
        if (branch == null) {
            throw new DomainException(HttpStatus.NOT_FOUND, "branch_not_found");
        }
        if (graphRunMapper.countActiveByBranchId(branch.getId()) > 0) {
            throw new DomainException(HttpStatus.CONFLICT, "branch_has_active_run");
        }
        return branch;
    }

    private GraphRunEntity insertQueuedUserRun(
            ThreadEntity thread, ThreadBranchEntity branch, ThreadRunHttpRequest body) {
        Instant now = Instant.now();
        GraphRunTriggerType triggerType = resolveTriggerType(body);
        Map<String, Object> triggerPayload = buildTriggerPayload(triggerType, body);
        String baseCheckpointId = body.baseCheckpointId() != null && !body.baseCheckpointId().isBlank()
                ? body.baseCheckpointId().trim()
                : branch.getHeadCheckpointId();

        GraphRunEntity run = new GraphRunEntity();
        run.setId(Ids.newId("run"));
        run.setThreadId(thread.getId());
        run.setBranchId(branch.getId());
        run.setGraphVersionId(thread.getDefaultGraphVersionId() != null
                ? thread.getDefaultGraphVersionId()
                : "gv_athena_conversation_v1");
        run.setSessionId(thread.getSessionId());
        run.setOwnerId(thread.getOwnerId());
        run.setOrigin("user");
        run.setModelProfileId(body.modelProfileId());
        run.setMetadata(body.metadata() == null ? Map.of() : body.metadata());
        run.setTriggerType(triggerType);
        run.setTriggerPayload(triggerPayload);
        run.setBaseCheckpointId(baseCheckpointId);
        run.setStatus(GraphRunStatus.QUEUED);
        run.setExecutionEpoch(0L);
        run.setMaxAttempts(3);
        run.setUsage(GraphRunUsage.EMPTY);
        run.setQueuedAt(now);
        run.setCreatedAt(now);
        run.setUpdatedAt(now);
        graphRunMapper.insert(run);
        return run;
    }

    private GraphRunTriggerType resolveTriggerType(ThreadRunHttpRequest body) {
        String raw = body.triggerType() == null ? "" : body.triggerType().trim().toUpperCase();
        if (raw.isEmpty()) {
            if (body.resumePayloads() != null && !body.resumePayloads().isEmpty()) {
                return GraphRunTriggerType.RESUME_INTERRUPT;
            }
            return GraphRunTriggerType.USER_MESSAGE;
        }
        return switch (raw) {
            case "RESUME_INTERRUPT", "RESUME" -> GraphRunTriggerType.RESUME_INTERRUPT;
            case "RETRY", "FORK_RETRY" -> GraphRunTriggerType.FORK_RETRY;
            case "USER_MESSAGE" -> GraphRunTriggerType.USER_MESSAGE;
            default -> throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "unsupported_trigger_type");
        };
    }

    private Map<String, Object> buildTriggerPayload(
            GraphRunTriggerType triggerType, ThreadRunHttpRequest body) {
        Map<String, Object> triggerPayload = new LinkedHashMap<>();
        if (triggerType == GraphRunTriggerType.RESUME_INTERRUPT) {
            if (body.resumePayloads() == null || body.resumePayloads().isEmpty()) {
                throw new DomainException(HttpStatus.UNPROCESSABLE_ENTITY, "resume_payloads_required");
            }
            triggerPayload.put("resume_payloads", body.resumePayloads());
            if (body.interruptNamespaces() != null && !body.interruptNamespaces().isEmpty()) {
                triggerPayload.put("interrupt_namespaces", body.interruptNamespaces());
            }
        }
        if (body.userText() != null && !body.userText().isBlank()) {
            triggerPayload.put("user_text", body.userText());
        }
        if (body.checkpointNs() != null && !body.checkpointNs().isBlank()) {
            triggerPayload.put("checkpoint_ns", body.checkpointNs().trim());
        }
        if (body.metadata() != null && !body.metadata().isEmpty()) {
            triggerPayload.put("metadata", body.metadata());
        }
        return triggerPayload;
    }
}
