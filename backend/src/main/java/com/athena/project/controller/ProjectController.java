package com.athena.project.controller;

import com.athena.project.model.ProjectModels.ProjectCreateRequest;
import com.athena.project.model.ProjectModels.ProjectListResponse;
import com.athena.project.model.ProjectModels.ProjectResponse;
import com.athena.project.model.ProjectModels.ProjectUpdateRequest;
import com.athena.security.model.AuthContext;
import com.athena.security.filter.AuthPrecheckFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import java.net.URI;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import com.athena.project.service.ProjectService;

/**
 * 项目目录 HTTP REST 接口（挂载于 /api/v1/projects）。
 */
@RestController
@RequestMapping("/api/v1/projects")
@Validated
public class ProjectController {

    private final ProjectService projectService;

    public ProjectController(ProjectService projectService) {
        this.projectService = projectService;
    }

    @PostMapping
    public ResponseEntity<ProjectResponse> createProject(
            @Valid @RequestBody ProjectCreateRequest body,
            HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        ProjectResponse created = projectService.create(auth.user().id(), body);
        return ResponseEntity.created(URI.create("/api/v1/projects/" + created.id())).body(created);
    }

    @GetMapping
    public ProjectListResponse listProjects(
            @RequestParam(defaultValue = "1") @Min(1) int page,
            @RequestParam(name = "page_size", defaultValue = "20") @Min(1) @Max(100) int pageSize,
            HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        return projectService.list(auth.user().id(), page, pageSize);
    }

    @GetMapping("/{project_id}")
    public ProjectResponse getProject(
            @PathVariable("project_id") @Size(min = 1, max = 64) String projectId,
            HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        return projectService.get(auth.user().id(), projectId);
    }

    @PatchMapping("/{project_id}")
    public ProjectResponse updateProject(
            @PathVariable("project_id") @Size(min = 1, max = 64) String projectId,
            @RequestBody ProjectUpdateRequest body,
            HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        return projectService.update(auth.user().id(), projectId, body);
    }

    @DeleteMapping("/{project_id}")
    public ResponseEntity<Void> deleteProject(
            @PathVariable("project_id") @Size(min = 1, max = 64) String projectId,
            @RequestParam(name = "detach_sessions", defaultValue = "false") boolean detachSessions,
            HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        projectService.delete(auth.user().id(), projectId, detachSessions);
        return ResponseEntity.noContent().build();
    }
}
