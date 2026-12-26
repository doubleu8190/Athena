package com.athena.graph.studio;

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
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin/studio")
public class AdminStudioGraphController {

    private final StudioGraphService studioGraphService;

    public AdminStudioGraphController(StudioGraphService studioGraphService) {
        this.studioGraphService = studioGraphService;
    }

    public record CreateGraphRequest(
            @JsonProperty("slug") String slug,
            @JsonProperty("name") String name,
            @JsonProperty("description") String description,
            @JsonProperty("spec") Map<String, Object> spec) {
    }

    public record SaveDraftRequest(
            @JsonProperty("spec") Map<String, Object> spec,
            @JsonProperty("ui_layout") Map<String, Object> uiLayout,
            @JsonProperty("change_summary") String changeSummary) {
    }

    public record ValidateSpecRequest(
            @JsonProperty("spec") Map<String, Object> spec) {
    }

    public record PublishGraphRequest(
            @JsonProperty("change_summary") String changeSummary) {
    }

    public record TestRunRequest(
            @JsonProperty("version_id") String versionId,
            @JsonProperty("model_profile_id") String modelProfileId,
            @JsonProperty("input") Map<String, Object> input) {
    }

    @GetMapping("/catalog")
    public Map<String, Object> getCatalog(HttpServletRequest request) {
        requireSuperAdmin(request);
        return studioGraphService.getCatalog();
    }

    @GetMapping("/graphs")
    public Map<String, Object> listGraphs(
            HttpServletRequest request,
            @RequestParam(value = "kind", required = false) String kind,
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "limit", defaultValue = "50") int limit,
            @RequestParam(value = "offset", defaultValue = "0") int offset) {
        requireSuperAdmin(request);
        return studioGraphService.listGraphs(kind, keyword, limit, offset);
    }

    @PostMapping("/graphs")
    public ResponseEntity<Map<String, Object>> createGraph(
            HttpServletRequest request,
            @RequestBody CreateGraphRequest body) {
        AuthContext ctx = requireSuperAdmin(request);
        Map<String, Object> created = studioGraphService.createGraph(
                ctx.user().id(), body.slug(), body.name(), body.description(), body.spec());
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @GetMapping("/graphs/{graph_id}")
    public Map<String, Object> getGraphDetail(
            HttpServletRequest request,
            @PathVariable("graph_id") String graphId,
            @RequestParam(value = "version_id", required = false) String versionId) {
        requireSuperAdmin(request);
        return studioGraphService.getGraphDetail(graphId, versionId);
    }

    @PutMapping("/graphs/{graph_id}/draft")
    public Map<String, Object> saveDraft(
            HttpServletRequest request,
            @PathVariable("graph_id") String graphId,
            @RequestBody SaveDraftRequest body) {
        AuthContext ctx = requireSuperAdmin(request);
        return studioGraphService.saveDraft(
                ctx.user().id(), graphId, body.spec(), body.uiLayout(), body.changeSummary());
    }

    @PostMapping("/graphs/{graph_id}/validate")
    public Map<String, Object> validateSpec(
            HttpServletRequest request,
            @PathVariable("graph_id") String graphId,
            @RequestBody ValidateSpecRequest body) {
        requireSuperAdmin(request);
        return studioGraphService.validateSpec(graphId, body.spec());
    }

    @PostMapping("/graphs/{graph_id}/publish")
    public Map<String, Object> publishDraft(
            HttpServletRequest request,
            @PathVariable("graph_id") String graphId,
            @RequestBody(required = false) PublishGraphRequest body) {
        AuthContext ctx = requireSuperAdmin(request);
        return studioGraphService.publishDraft(
                ctx.user().id(), graphId, body == null ? null : body.changeSummary());
    }

    @PostMapping("/graphs/{graph_id}/versions/{version_id}/activate")
    public Map<String, Object> activateVersion(
            HttpServletRequest request,
            @PathVariable("graph_id") String graphId,
            @PathVariable("version_id") String versionId) {
        requireSuperAdmin(request);
        return studioGraphService.activateVersion(graphId, versionId);
    }

    @PostMapping("/graphs/{graph_id}/test-run")
    public ResponseEntity<Map<String, Object>> createTestRun(
            HttpServletRequest request,
            @PathVariable("graph_id") String graphId,
            @RequestBody(required = false) TestRunRequest body) {
        AuthContext ctx = requireSuperAdmin(request);
        Map<String, Object> created = studioGraphService.createTestRun(
                ctx.user().id(),
                graphId,
                body == null ? null : body.versionId(),
                body == null ? null : body.modelProfileId(),
                body == null ? Map.of() : body.input());
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    private static AuthContext requireSuperAdmin(HttpServletRequest request) {
        AuthContext ctx = AuthPrecheckFilter.requireAuth(request);
        if (ctx.user().role() != UserRole.SUPER_ADMIN) {
            throw new DomainException(HttpStatus.FORBIDDEN, "super_admin_required");
        }
        return ctx;
    }
}
