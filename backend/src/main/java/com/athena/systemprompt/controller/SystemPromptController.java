package com.athena.systemprompt.controller;

import com.athena.security.model.AuthContext;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.systemprompt.model.SystemPromptModels.SystemPromptRestoreRequest;
import com.athena.systemprompt.model.SystemPromptModels.SystemPromptSaveRequest;
import com.athena.systemprompt.model.SystemPromptModels.SystemPromptVersionListResponse;
import com.athena.systemprompt.model.SystemPromptModels.SystemPromptVersionResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import com.athena.systemprompt.service.SystemPromptService;

/**
 * 管理员系统提示词版本管理 HTTP REST 接口（挂载于 /api/v1/admin/system-prompts）。
 */
@RestController
@RequestMapping("/api/v1/admin/system-prompts")
@Validated
public class SystemPromptController {

    private final SystemPromptService systemPromptService;

    public SystemPromptController(SystemPromptService systemPromptService) {
        this.systemPromptService = systemPromptService;
    }

    @GetMapping("/{kind}")
    public SystemPromptVersionResponse getCurrent(
            @PathVariable("kind") String kind, HttpServletRequest request) {
        AuthContext actor = AuthPrecheckFilter.requireAuth(request);
        return systemPromptService.getCurrent(actor, kind);
    }

    @GetMapping("/{kind}/versions")
    public SystemPromptVersionListResponse listVersions(
            @PathVariable("kind") String kind,
            @RequestParam(defaultValue = "1") @Min(1) int page,
            @RequestParam(name = "page_size", defaultValue = "20") @Min(1) @Max(100) int pageSize,
            HttpServletRequest request) {
        AuthContext actor = AuthPrecheckFilter.requireAuth(request);
        return systemPromptService.listVersions(actor, kind, page, pageSize);
    }

    @GetMapping("/{kind}/versions/{version_id}")
    public SystemPromptVersionResponse getVersion(
            @PathVariable("kind") String kind,
            @PathVariable("version_id") @Size(min = 1, max = 128) String versionId,
            HttpServletRequest request) {
        AuthContext actor = AuthPrecheckFilter.requireAuth(request);
        return systemPromptService.getVersion(actor, kind, versionId);
    }

    @PostMapping("/{kind}/versions")
    public SystemPromptVersionResponse saveVersion(
            @PathVariable("kind") String kind,
            @Valid @RequestBody SystemPromptSaveRequest body,
            HttpServletRequest request) {
        AuthContext actor = AuthPrecheckFilter.requireAuth(request);
        return systemPromptService.save(actor, kind, body);
    }

    @PostMapping("/{kind}/restore")
    public SystemPromptVersionResponse restoreVersion(
            @PathVariable("kind") String kind,
            @Valid @RequestBody SystemPromptRestoreRequest body,
            HttpServletRequest request) {
        AuthContext actor = AuthPrecheckFilter.requireAuth(request);
        return systemPromptService.restore(actor, kind, body);
    }
}
