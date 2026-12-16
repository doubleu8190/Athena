package com.athena.llm.controller;

import com.athena.llm.model.LlmModels.CompressionPolicyRequest;
import com.athena.llm.model.LlmModels.CompressionPolicyResponse;
import com.athena.llm.model.LlmModels.ModelProfileCreateRequest;
import com.athena.llm.model.LlmModels.ModelProfileDefaultRequest;
import com.athena.llm.model.LlmModels.ModelProfileEnabledRequest;
import com.athena.llm.model.LlmModels.ModelProfileListResponse;
import com.athena.llm.model.LlmModels.ModelProfileResponse;
import com.athena.llm.model.LlmModels.ModelProfileUpdatePatch;
import com.athena.llm.model.LlmModels.UserModelCatalogResponse;
import com.athena.security.filter.AuthPrecheckFilter;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import com.athena.llm.service.ModelProfileService;

/**
 * 模型目录、管理员模型配置版本及上下文压缩策略 HTTP 控制器（共 9 个端点）。
 */
@RestController
public class LlmController {

    private final ModelProfileService modelProfileService;

    public LlmController(ModelProfileService modelProfileService) {
        this.modelProfileService = modelProfileService;
    }

    @GetMapping("/api/v1/admin/llm/model-profiles")
    public ModelProfileListResponse listProfiles(HttpServletRequest request) {
        return modelProfileService.listWithDefault(AuthPrecheckFilter.requireAuth(request));
    }

    @PostMapping("/api/v1/admin/llm/model-profiles")
    public ResponseEntity<ModelProfileResponse> createProfile(
            HttpServletRequest request, @RequestBody ModelProfileCreateRequest body) {
        ModelProfileResponse created = modelProfileService.create(AuthPrecheckFilter.requireAuth(request), body);
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @PutMapping("/api/v1/admin/llm/model-profiles/{profile_id}/enabled")
    public ModelProfileResponse setEnabled(
            HttpServletRequest request,
            @PathVariable("profile_id") String profileId,
            @RequestBody ModelProfileEnabledRequest body) {
        return modelProfileService.setEnabled(
                AuthPrecheckFilter.requireAuth(request), profileId, body != null ? body.enabled() : null);
    }

    @PatchMapping("/api/v1/admin/llm/model-profiles/{profile_id}")
    public ModelProfileResponse updateProfile(
            HttpServletRequest request,
            @PathVariable("profile_id") String profileId,
            @RequestBody JsonNode body) {
        ModelProfileUpdatePatch patch = ModelProfileUpdatePatch.fromJsonNode(body);
        return modelProfileService.update(AuthPrecheckFilter.requireAuth(request), profileId, patch);
    }

    @DeleteMapping("/api/v1/admin/llm/model-profiles/{profile_id}")
    public ResponseEntity<Void> deleteProfile(
            HttpServletRequest request, @PathVariable("profile_id") String profileId) {
        modelProfileService.delete(AuthPrecheckFilter.requireAuth(request), profileId);
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/api/v1/admin/llm/model-profiles/default")
    public ModelProfileResponse setDefault(
            HttpServletRequest request, @RequestBody ModelProfileDefaultRequest body) {
        return modelProfileService.setDefault(
                AuthPrecheckFilter.requireAuth(request), body != null ? body.profileId() : null);
    }

    @GetMapping("/api/v1/admin/llm/compression-policy")
    public CompressionPolicyResponse getCompressionPolicy(HttpServletRequest request) {
        return modelProfileService.getCompressionPolicy(AuthPrecheckFilter.requireAuth(request));
    }

    @PutMapping("/api/v1/admin/llm/compression-policy")
    public CompressionPolicyResponse setCompressionPolicy(
            HttpServletRequest request, @RequestBody CompressionPolicyRequest body) {
        return modelProfileService.setCompressionPolicy(AuthPrecheckFilter.requireAuth(request), body);
    }

    @GetMapping("/api/v1/models")
    public UserModelCatalogResponse listUserModels(HttpServletRequest request) {
        AuthPrecheckFilter.requireAuth(request);
        return modelProfileService.listUserCatalog();
    }

}
