package com.athena.preference.controller;

import com.athena.memory.service.MemoryService;
import com.athena.preference.model.PreferenceModels.CreateUserMemoryRequest;
import com.athena.preference.model.PreferenceModels.UpdateUserMemoryRequest;
import com.athena.preference.model.PreferenceModels.UpdateUserWorkProfileRequest;
import com.athena.preference.model.PreferenceModels.UserMemoryListResponse;
import com.athena.preference.model.PreferenceModels.UserMemoryResponse;
import com.athena.preference.model.PreferenceModels.UserWorkProfileResponse;
import com.athena.preference.model.UserMemorySource;
import com.athena.preference.service.PreferenceService;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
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

/**
 * 个人工作偏好与显式记忆 HTTP REST 接口（挂载于 /api/v1/me）。
 */
@RestController
@RequestMapping("/api/v1/me")
@Validated
public class PreferenceController {

    private final PreferenceService preferenceService;
    private final MemoryService memoryService;

    public PreferenceController(PreferenceService preferenceService) {
        this(preferenceService, Optional.empty());
    }

    @Autowired
    public PreferenceController(
            PreferenceService preferenceService, Optional<MemoryService> memoryService) {
        this.preferenceService = preferenceService;
        this.memoryService = memoryService != null ? memoryService.orElse(null) : null;
    }

    @GetMapping("/preferences")
    public UserWorkProfileResponse getPreferences(HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        return preferenceService.getPreferences(auth.user().id());
    }

    @PutMapping("/preferences")
    public UserWorkProfileResponse updatePreferences(
            @Valid @RequestBody UpdateUserWorkProfileRequest body,
            HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        return preferenceService.updatePreferences(
                auth.user().id(), body.customInstructions(), body.memoryEnabled());
    }

    @GetMapping("/memories")
    public UserMemoryListResponse listMemories(
            @RequestParam(value = "scope", required = false) String scope,
            @RequestParam(value = "project_id", required = false) String projectId,
            @RequestParam(value = "category", required = false) String category,
            @RequestParam(value = "pinned", required = false) Boolean pinned,
            @RequestParam(value = "q", required = false) String query,
            @RequestParam(value = "page", required = false) @Min(1) Integer page,
            @RequestParam(value = "page_size", required = false) @Min(1) @Max(100) Integer pageSize,
            HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        if (memoryService != null) {
            return memoryService.listMemories(
                    auth.user().id(), scope, projectId, category, pinned, query, page, pageSize);
        }
        return preferenceService.listMemories(auth.user().id());
    }

    @PostMapping("/memories")
    public ResponseEntity<UserMemoryResponse> createMemory(
            @Valid @RequestBody CreateUserMemoryRequest body,
            HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        UserMemoryResponse created =
                memoryService != null
                        ? memoryService
                                .saveMemory(
                                        auth.user().id(),
                                        body.content(),
                                        body.scope(),
                                        body.projectId(),
                                        body.category(),
                                        body.pinned(),
                                        UserMemorySource.MANUAL,
                                        null)
                                .memory()
                        : preferenceService.createMemory(
                                auth.user().id(), body.content(), UserMemorySource.MANUAL);
        return ResponseEntity.created(URI.create("/api/v1/me/memories/" + created.id()))
                .body(created);
    }

    @PatchMapping("/memories/{memory_id}")
    public UserMemoryResponse updateMemory(
            @PathVariable("memory_id") @Size(min = 1, max = 64) String memoryId,
            @Valid @RequestBody UpdateUserMemoryRequest body,
            HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        if (memoryService != null) {
            return memoryService.updateMemory(
                    auth.user().id(), memoryId, body.content(), body.category(), body.pinned());
        }
        return preferenceService.updateMemory(auth.user().id(), memoryId, body.content());
    }

    @DeleteMapping("/memories/{memory_id}")
    public ResponseEntity<Void> deleteMemory(
            @PathVariable("memory_id") @Size(min = 1, max = 64) String memoryId,
            HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        if (memoryService != null) {
            memoryService.deleteMemory(auth.user().id(), memoryId);
        } else {
            preferenceService.deleteMemory(auth.user().id(), memoryId);
        }
        return ResponseEntity.noContent().build();
    }
}
