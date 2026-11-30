package com.athena.preference.controller;

import com.athena.preference.model.PreferenceModels.CreateUserMemoryRequest;
import com.athena.preference.model.PreferenceModels.UpdateUserMemoryRequest;
import com.athena.preference.model.PreferenceModels.UpdateUserWorkProfileRequest;
import com.athena.preference.model.PreferenceModels.UserMemoryListResponse;
import com.athena.preference.model.PreferenceModels.UserMemoryResponse;
import com.athena.preference.model.PreferenceModels.UserWorkProfileResponse;
import com.athena.security.model.AuthContext;
import com.athena.security.filter.AuthPrecheckFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import java.net.URI;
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
import org.springframework.web.bind.annotation.RestController;
import com.athena.preference.model.UserMemorySource;
import com.athena.preference.service.PreferenceService;

/**
 * 个人工作偏好与显式记忆 HTTP REST 接口（挂载于 /api/v1/me）。
 */
@RestController
@RequestMapping("/api/v1/me")
@Validated
public class PreferenceController {

    private final PreferenceService preferenceService;

    public PreferenceController(PreferenceService preferenceService) {
        this.preferenceService = preferenceService;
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
    public UserMemoryListResponse listMemories(HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        return preferenceService.listMemories(auth.user().id());
    }

    @PostMapping("/memories")
    public ResponseEntity<UserMemoryResponse> createMemory(
            @Valid @RequestBody CreateUserMemoryRequest body,
            HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        UserMemoryResponse created = preferenceService.createMemory(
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
        return preferenceService.updateMemory(auth.user().id(), memoryId, body.content());
    }

    @DeleteMapping("/memories/{memory_id}")
    public ResponseEntity<Void> deleteMemory(
            @PathVariable("memory_id") @Size(min = 1, max = 64) String memoryId,
            HttpServletRequest request) {
        AuthContext auth = AuthPrecheckFilter.requireAuth(request);
        preferenceService.deleteMemory(auth.user().id(), memoryId);
        return ResponseEntity.noContent().build();
    }
}
