package com.athena.graph.studio;

import com.athena.graph.timetravel.TimeTravelModels.ForkResult;
import com.athena.security.enums.UserRole;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.athena.web.DomainException;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin/studio")
public class AdminStudioDebugController {

    private final StudioDebugService studioDebugService;

    public AdminStudioDebugController(StudioDebugService studioDebugService) {
        this.studioDebugService = studioDebugService;
    }

    public record StudioForkRequest(
            @JsonProperty("target_checkpoint_id") String targetCheckpointId,
            @JsonProperty("checkpoint_ns") String checkpointNs,
            @JsonProperty("source_branch_id") String sourceBranchId,
            @JsonProperty("branch_name") String branchName,
            @JsonProperty("state_patch") Map<String, Object> statePatch,
            @JsonProperty("override_model_profile_id") String overrideModelProfileId,
            @JsonProperty("override_prompt_version_id") String overridePromptVersionId,
            @JsonProperty("override_graph_version_id") String overrideGraphVersionId,
            @JsonProperty("resume_immediately") Boolean resumeImmediately) {
    }

    @GetMapping("/runs")
    public Map<String, Object> listRuns(
            HttpServletRequest request,
            @RequestParam(value = "graph_id", required = false) String graphId,
            @RequestParam(value = "graph_version_id", required = false) String graphVersionId,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "thread_id", required = false) String threadId,
            @RequestParam(value = "limit", defaultValue = "30") int limit,
            @RequestParam(value = "offset", defaultValue = "0") int offset) {
        requireSuperAdmin(request);
        return studioDebugService.listRuns(graphId, graphVersionId, status, threadId, limit, offset);
    }

    @GetMapping("/runs/{run_id}/trace-snapshot")
    public Map<String, Object> getTraceSnapshot(
            HttpServletRequest request,
            @PathVariable("run_id") String runId) {
        requireSuperAdmin(request);
        return studioDebugService.getTraceSnapshot(runId);
    }

    @GetMapping("/checkpoints/{checkpoint_id}/diff")
    public Map<String, Object> getCheckpointDiff(
            HttpServletRequest request,
            @PathVariable("checkpoint_id") String checkpointId,
            @RequestParam(value = "checkpoint_ns", defaultValue = "") String checkpointNs,
            @RequestParam(value = "compare_to", required = false) String compareTo) {
        requireSuperAdmin(request);
        return studioDebugService.getCheckpointDiff(checkpointId, checkpointNs, compareTo);
    }

    @GetMapping("/artifacts/{artifact_id}")
    public Map<String, Object> getArtifactContent(
            HttpServletRequest request,
            @PathVariable("artifact_id") String artifactId) {
        requireSuperAdmin(request);
        return studioDebugService.getArtifactContent(artifactId);
    }

    @GetMapping("/versions/{version_id}")
    public Map<String, Object> getVersionSpec(
            HttpServletRequest request,
            @PathVariable("version_id") String versionId) {
        requireSuperAdmin(request);
        return studioDebugService.getVersionSpec(versionId);
    }

    @PostMapping("/threads/{thread_id}/fork")
    public ResponseEntity<ForkResult> forkThread(
            HttpServletRequest request,
            @PathVariable("thread_id") String threadId,
            @RequestBody StudioForkRequest body) {
        AuthContext ctx = requireSuperAdmin(request);
        boolean resume = body.resumeImmediately() == null || body.resumeImmediately();
        ForkResult result = studioDebugService.forkForDebug(
                ctx.user().id(),
                threadId,
                body.targetCheckpointId(),
                body.checkpointNs(),
                body.sourceBranchId(),
                body.branchName(),
                body.statePatch(),
                body.overrideModelProfileId(),
                body.overridePromptVersionId(),
                body.overrideGraphVersionId(),
                resume);
        return ResponseEntity.status(HttpStatus.CREATED).body(result);
    }

    private static AuthContext requireSuperAdmin(HttpServletRequest request) {
        AuthContext ctx = AuthPrecheckFilter.requireAuth(request);
        if (ctx.user().role() != UserRole.SUPER_ADMIN) {
            throw new DomainException(HttpStatus.FORBIDDEN, "super_admin_required");
        }
        return ctx;
    }
}
