package com.athena.subagent.controller;

import com.athena.security.model.AuthContext;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.subagent.model.SubagentModels.SubagentAvailableToolsResponse;
import com.athena.subagent.model.SubagentModels.SubagentCreateRequest;
import com.athena.subagent.model.SubagentModels.SubagentEnabledRequest;
import com.athena.subagent.model.SubagentModels.SubagentListResponse;
import com.athena.subagent.model.SubagentModels.SubagentResponse;
import com.athena.subagent.model.SubagentModels.SubagentUpdateRequest;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import com.athena.subagent.service.SubagentService;

/**
 * 管理员 Subagent 配置管理 REST 控制器（7 个端点）。
 */
@RestController
@RequestMapping("/api/v1/admin/subagents")
@Validated
public class SubagentController {

    private final SubagentService subagentService;

    public SubagentController(SubagentService subagentService) {
        this.subagentService = subagentService;
    }

    @GetMapping("")
    public SubagentListResponse listSubagents(
            HttpServletRequest request,
            @RequestParam(name = "offset", defaultValue = "0") @Min(0) int offset,
            @RequestParam(name = "limit", defaultValue = "20") @Min(1) @Max(100) int limit,
            @RequestParam(name = "enabled", required = false) Boolean enabled) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        return subagentService.listSubagents(auth, offset, limit, enabled);
    }

    @GetMapping("/available-tools")
    public SubagentAvailableToolsResponse listAvailableTools(HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        return subagentService.listAvailableTools(auth);
    }

    @PostMapping("")
    public ResponseEntity<SubagentResponse> createSubagent(
            HttpServletRequest request, @Valid @RequestBody SubagentCreateRequest body) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        SubagentResponse created = subagentService.createSubagent(auth, body);
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @GetMapping("/{subagent_id}")
    public SubagentResponse getSubagent(
            HttpServletRequest request, @PathVariable("subagent_id") String subagentId) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        return subagentService.getSubagent(auth, subagentId);
    }

    @PatchMapping("/{subagent_id}")
    public SubagentResponse updateSubagent(
            HttpServletRequest request,
            @PathVariable("subagent_id") String subagentId,
            @Valid @RequestBody SubagentUpdateRequest body) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        return subagentService.updateSubagent(auth, subagentId, body);
    }

    @PutMapping("/{subagent_id}/enabled")
    public SubagentResponse setSubagentEnabled(
            HttpServletRequest request,
            @PathVariable("subagent_id") String subagentId,
            @Valid @RequestBody SubagentEnabledRequest body) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        return subagentService.setSubagentEnabled(auth, subagentId, body);
    }

    @DeleteMapping("/{subagent_id}")
    public ResponseEntity<Void> deleteSubagent(
            HttpServletRequest request, @PathVariable("subagent_id") String subagentId) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        subagentService.deleteSubagent(auth, subagentId);
        return ResponseEntity.noContent().build();
    }
}
