package com.athena.graph.controller;

import com.athena.graph.api.WorkflowCommandFacade;
import com.athena.graph.api.WorkflowCommandFacade.BranchLocator;
import com.athena.graph.api.WorkflowCommandFacade.WorkflowActor;
import com.athena.graph.api.WorkflowQueryFacade;
import com.athena.graph.timetravel.ForkReason;
import com.athena.graph.timetravel.ThreadRunCommandService.CreateThreadRunCommand;
import com.athena.graph.timetravel.ThreadRunCommandService.CreatedThreadRun;
import com.athena.graph.timetravel.ThreadRunCommandService.UpgradeBranchGraphVersionCommand;
import com.athena.graph.timetravel.ThreadRunCommandService.UpgradeBranchGraphVersionResult;
import com.athena.graph.timetravel.TimeTravelModels.ActivateBranchResponse;
import com.athena.graph.timetravel.TimeTravelModels.BranchMessagesResponse;
import com.athena.graph.timetravel.TimeTravelModels.BranchTreeResponse;
import com.athena.graph.timetravel.TimeTravelModels.ForkRequest;
import com.athena.graph.timetravel.TimeTravelModels.ForkResult;
import com.athena.security.enums.UserRole;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.time.Instant;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/threads")
public class ThreadBranchController {

    private final WorkflowQueryFacade queryFacade;
    private final WorkflowCommandFacade commandFacade;

    public ThreadBranchController(
            WorkflowQueryFacade queryFacade,
            WorkflowCommandFacade commandFacade) {
        this.queryFacade = queryFacade;
        this.commandFacade = commandFacade;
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
            @JsonProperty("start_checkpoint_id") String startCheckpointId,
            @JsonProperty("checkpoint_ns") String checkpointNs,
            @JsonProperty("metadata") Map<String, Object> metadata) {
    }

    public record ThreadRunHttpResponse(
            @JsonProperty("id") String id,
            @JsonProperty("thread_id") String threadId,
            @JsonProperty("branch_id") String branchId,
            @JsonProperty("graph_version_id") String graphVersionId,
            @JsonProperty("status") String status,
            @JsonProperty("start_checkpoint_id") String startCheckpointId,
            @JsonProperty("created_at") Instant createdAt) {
    }

    public record UpgradeBranchGraphVersionHttpRequest(
            @JsonProperty("target_graph_version_id") String targetGraphVersionId,
            @JsonProperty("confirm_graph_migration") Boolean confirmGraphMigration) {
    }

    public record UpgradeBranchGraphVersionHttpResponse(
            @JsonProperty("thread_id") String threadId,
            @JsonProperty("branch_id") String branchId,
            @JsonProperty("previous_graph_version_id") String previousGraphVersionId,
            @JsonProperty("graph_version_id") String graphVersionId,
            @JsonProperty("warnings") java.util.List<Map<String, String>> warnings) {
    }

    @GetMapping("/by-session/{session_id}/branches")
    public BranchTreeResponse listBranchesBySession(
            HttpServletRequest request,
            @PathVariable("session_id") String sessionId) {
        AuthContext ctx = AuthPrecheckFilter.requireAuth(request);
        boolean isSuperAdmin = ctx.user().role() == UserRole.SUPER_ADMIN;
        return queryFacade.listBranchesBySession(
                sessionId, new WorkflowActor(ctx.user().id(), isSuperAdmin));
    }

    @GetMapping("/{thread_id}/branches")
    public BranchTreeResponse listBranches(
            HttpServletRequest request,
            @PathVariable("thread_id") String threadId) {
        AuthContext ctx = AuthPrecheckFilter.requireAuth(request);
        boolean isSuperAdmin = ctx.user().role() == UserRole.SUPER_ADMIN;
        return queryFacade.listBranchesByThread(
                threadId, new WorkflowActor(ctx.user().id(), isSuperAdmin));
    }

    @PostMapping("/{thread_id}/branches/{branch_id}/activate")
    public ActivateBranchResponse activateBranch(
            HttpServletRequest request,
            @PathVariable("thread_id") String threadId,
            @PathVariable("branch_id") String branchId) {
        AuthContext ctx = AuthPrecheckFilter.requireAuth(request);
        boolean isSuperAdmin = ctx.user().role() == UserRole.SUPER_ADMIN;
        return commandFacade.activateBranch(
                new BranchLocator(threadId, branchId),
                new WorkflowActor(ctx.user().id(), isSuperAdmin));
    }

    @GetMapping("/{thread_id}/branches/{branch_id}/messages")
    public BranchMessagesResponse listBranchMessages(
            HttpServletRequest request,
            @PathVariable("thread_id") String threadId,
            @PathVariable("branch_id") String branchId) {
        AuthContext ctx = AuthPrecheckFilter.requireAuth(request);
        boolean isSuperAdmin = ctx.user().role() == UserRole.SUPER_ADMIN;
        return queryFacade.listBranchMessages(
                new BranchLocator(threadId, branchId),
                new WorkflowActor(ctx.user().id(), isSuperAdmin));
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
        ForkResult result = commandFacade.forkAndResume(
                new WorkflowActor(ctx.user().id(), isSuperAdmin),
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
    public ResponseEntity<ThreadRunHttpResponse> createThreadRun(
            HttpServletRequest request,
            @PathVariable("thread_id") String threadId,
            @RequestBody ThreadRunHttpRequest body) {
        AuthContext ctx = AuthPrecheckFilter.requireAuth(request);
        boolean isSuperAdmin = ctx.user().role() == UserRole.SUPER_ADMIN;
        CreatedThreadRun created = commandFacade.createQueuedUserRun(
                new CreateThreadRunCommand(
                        threadId,
                        ctx.user().id(),
                        isSuperAdmin,
                        body.branchId(),
                        body.modelProfileId(),
                        body.userText(),
                        body.triggerType(),
                        body.resumePayloads(),
                        body.interruptNamespaces(),
                        body.startCheckpointId(),
                        body.checkpointNs(),
                        body.metadata()));
        return ResponseEntity.created(
                URI.create("/api/v1/threads/" + created.threadId() + "/runs/" + created.id()))
                .body(new ThreadRunHttpResponse(
                        created.id(),
                        created.threadId(),
                        created.branchId(),
                        created.graphVersionId(),
                        created.status(),
                        created.startCheckpointId(),
                        created.createdAt()));
    }

    @PostMapping("/{thread_id}/branches/{branch_id}/graph-version")
    public UpgradeBranchGraphVersionHttpResponse upgradeBranchGraphVersion(
            HttpServletRequest request,
            @PathVariable("thread_id") String threadId,
            @PathVariable("branch_id") String branchId,
            @RequestBody UpgradeBranchGraphVersionHttpRequest body) {
        AuthContext ctx = AuthPrecheckFilter.requireAuth(request);
        boolean isSuperAdmin = ctx.user().role() == UserRole.SUPER_ADMIN;
        UpgradeBranchGraphVersionResult result = commandFacade.upgradeBranchGraphVersion(
                new UpgradeBranchGraphVersionCommand(
                        threadId,
                        branchId,
                        ctx.user().id(),
                        isSuperAdmin,
                        body == null ? null : body.targetGraphVersionId(),
                        body != null && Boolean.TRUE.equals(body.confirmGraphMigration())));
        return new UpgradeBranchGraphVersionHttpResponse(
                result.threadId(),
                result.branchId(),
                result.previousGraphVersionId(),
                result.graphVersionId(),
                result.warnings().stream()
                        .map(w -> Map.of(
                                "code", w.code(),
                                "severity", w.severity(),
                                "detail", w.detail()))
                        .toList());
    }
}
