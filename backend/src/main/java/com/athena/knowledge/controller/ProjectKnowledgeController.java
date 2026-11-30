package com.athena.knowledge.controller;

import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseResponse;
import com.athena.security.model.AuthContext;
import com.athena.security.filter.AuthPrecheckFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import com.athena.knowledge.service.KnowledgeService;

/**
 * 项目知识库绑定 HTTP REST 接口（挂载于 /api/v1/projects/{project_id}/knowledge-bases，共 3 个端点）。
 */
@RestController
@RequestMapping("/api/v1/projects/{project_id}/knowledge-bases")
public class ProjectKnowledgeController {

    private final KnowledgeService knowledgeService;

    public ProjectKnowledgeController(KnowledgeService knowledgeService) {
        this.knowledgeService = knowledgeService;
    }

    /**
     * 1. 列出项目已绑定且当前用户仍具读权限的知识库列表。
     */
    @GetMapping
    public List<KnowledgeBaseResponse> listProjectKnowledgeBases(
            @PathVariable("project_id") String projectId, HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        return knowledgeService.listProjectBases(auth.user().id(), projectId);
    }

    /**
     * 2. 幂等绑定项目与指定知识库。
     */
    @PutMapping("/{base_id}")
    public ResponseEntity<Void> bindKnowledgeBase(
            @PathVariable("project_id") String projectId,
            @PathVariable("base_id") String baseId,
            HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        knowledgeService.bindProjectBase(auth.user().id(), projectId, baseId);
        return ResponseEntity.noContent().build();
    }

    /**
     * 3. 幂等解除项目与指定知识库的绑定。
     */
    @DeleteMapping("/{base_id}")
    public ResponseEntity<Void> unbindKnowledgeBase(
            @PathVariable("project_id") String projectId,
            @PathVariable("base_id") String baseId,
            HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        knowledgeService.unbindProjectBase(auth.user().id(), projectId, baseId);
        return ResponseEntity.noContent().build();
    }
}
