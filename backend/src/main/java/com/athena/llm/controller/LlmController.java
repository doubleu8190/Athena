package com.athena.llm.controller;

import com.athena.llm.model.LlmModels.CompressionPolicyRequest;
import com.athena.llm.model.LlmModels.CompressionPolicyResponse;
import com.athena.llm.model.LlmModels.LlmProviderCreateRequest;
import com.athena.llm.model.LlmModels.LlmProviderCreateResponse;
import com.athena.llm.model.LlmModels.LlmProviderDriverListResponse;
import com.athena.llm.model.LlmModels.LlmProviderEnabledRequest;
import com.athena.llm.model.LlmModels.LlmProviderListResponse;
import com.athena.llm.model.LlmModels.LlmProviderResponse;
import com.athena.llm.model.LlmModels.LlmProviderSyncSummary;
import com.athena.llm.model.LlmModels.LlmProviderUpdatePatch;
import com.athena.llm.model.LlmModels.ModelProfileCreateRequest;
import com.athena.llm.model.LlmModels.ModelProfileDefaultRequest;
import com.athena.llm.model.LlmModels.ModelProfileEnabledRequest;
import com.athena.llm.model.LlmModels.ModelProfileListResponse;
import com.athena.llm.model.LlmModels.ModelProfileResponse;
import com.athena.llm.model.LlmModels.ModelProfileUpdatePatch;
import com.athena.llm.model.LlmModels.UserModelCatalogResponse;
import com.athena.llm.service.LlmProviderService;
import com.athena.llm.service.ModelProfileService;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * LLM 供应商实例、模型目录、模型配置版本及上下文压缩策略 HTTP 控制器（共 16 个端点）。
 */
@RestController
public class LlmController {

    private final ModelProfileService modelProfileService;
    private final LlmProviderService llmProviderService;

    public LlmController(
            ModelProfileService modelProfileService,
            LlmProviderService llmProviderService) {
        this.modelProfileService = modelProfileService;
        this.llmProviderService = llmProviderService;
    }

    // ==================== 供应商驱动与实例管理（7 个端点） ====================

    @GetMapping("/api/v1/admin/llm/provider-drivers")
    public LlmProviderDriverListResponse listProviderDrivers(HttpServletRequest request) {
        return llmProviderService.listDrivers(AuthPrecheckFilter.requireAuth(request));
    }

    @GetMapping("/api/v1/admin/llm/providers")
    public LlmProviderListResponse listProviders(HttpServletRequest request) {
        return llmProviderService.listProviders(AuthPrecheckFilter.requireAuth(request));
    }

    @PostMapping("/api/v1/admin/llm/providers")
    public ResponseEntity<LlmProviderCreateResponse> createProvider(
            HttpServletRequest request, @RequestBody LlmProviderCreateRequest body) {
        LlmProviderCreateResponse created =
                llmProviderService.createProvider(AuthPrecheckFilter.requireAuth(request), body);
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @PatchMapping("/api/v1/admin/llm/providers/{provider_id}")
    public LlmProviderResponse updateProvider(
            HttpServletRequest request,
            @PathVariable("provider_id") String providerId,
            @RequestBody JsonNode body) {
        LlmProviderUpdatePatch patch = LlmProviderUpdatePatch.fromJsonNode(body);
        return llmProviderService.updateProvider(
                AuthPrecheckFilter.requireAuth(request), providerId, patch);
    }

    @PutMapping("/api/v1/admin/llm/providers/{provider_id}/enabled")
    public LlmProviderResponse setProviderEnabled(
            HttpServletRequest request,
            @PathVariable("provider_id") String providerId,
            @RequestBody LlmProviderEnabledRequest body) {
        return llmProviderService.setProviderEnabled(
                AuthPrecheckFilter.requireAuth(request),
                providerId,
                body != null ? body.enabled() : null);
    }

    @DeleteMapping("/api/v1/admin/llm/providers/{provider_id}")
    public ResponseEntity<Void> deleteProvider(
            HttpServletRequest request, @PathVariable("provider_id") String providerId) {
        llmProviderService.deleteProvider(AuthPrecheckFilter.requireAuth(request), providerId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/api/v1/admin/llm/providers/{provider_id}/sync-models")
    public LlmProviderSyncSummary syncProviderModels(
            HttpServletRequest request, @PathVariable("provider_id") String providerId) {
        return llmProviderService.syncProviderModels(
                AuthPrecheckFilter.requireAuth(request), providerId);
    }

    // ==================== 模型配置与压缩策略（9 个端点） ====================

    @GetMapping("/api/v1/admin/llm/model-profiles")
    public ModelProfileListResponse listProfiles(
            HttpServletRequest request,
            @RequestParam(value = "provider_id", required = false) String providerId,
            @RequestParam(value = "enabled", required = false) Boolean enabled) {
        return modelProfileService.listWithDefault(
                AuthPrecheckFilter.requireAuth(request), providerId, enabled);
    }

    @PostMapping("/api/v1/admin/llm/model-profiles")
    public ResponseEntity<ModelProfileResponse> createProfile(
            HttpServletRequest request, @RequestBody ModelProfileCreateRequest body) {
        ModelProfileResponse created =
                modelProfileService.create(AuthPrecheckFilter.requireAuth(request), body);
        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @PutMapping("/api/v1/admin/llm/model-profiles/{profile_id}/enabled")
    public ModelProfileResponse setEnabled(
            HttpServletRequest request,
            @PathVariable("profile_id") String profileId,
            @RequestBody ModelProfileEnabledRequest body) {
        return modelProfileService.setEnabled(
                AuthPrecheckFilter.requireAuth(request),
                profileId,
                body != null ? body.enabled() : null);
    }

    @PatchMapping("/api/v1/admin/llm/model-profiles/{profile_id}")
    public ModelProfileResponse updateProfile(
            HttpServletRequest request,
            @PathVariable("profile_id") String profileId,
            @RequestBody JsonNode body) {
        ModelProfileUpdatePatch patch = ModelProfileUpdatePatch.fromJsonNode(body);
        return modelProfileService.update(
                AuthPrecheckFilter.requireAuth(request), profileId, patch);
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
        return modelProfileService.setCompressionPolicy(
                AuthPrecheckFilter.requireAuth(request), body);
    }

    @GetMapping("/api/v1/models")
    public UserModelCatalogResponse listUserModels(HttpServletRequest request) {
        AuthPrecheckFilter.requireAuth(request);
        return modelProfileService.listUserCatalog();
    }
}
