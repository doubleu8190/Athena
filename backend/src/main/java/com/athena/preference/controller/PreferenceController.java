package com.athena.preference.controller;

import com.athena.preference.model.PreferenceModels.UpdateUserWorkProfileRequest;
import com.athena.preference.model.PreferenceModels.UserWorkProfileResponse;
import com.athena.preference.service.PreferenceService;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 个人工作偏好 HTTP REST 接口（挂载于 /api/v1/me）。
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
}
