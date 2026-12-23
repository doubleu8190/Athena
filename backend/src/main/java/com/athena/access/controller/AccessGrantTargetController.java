package com.athena.access.controller;

import com.athena.access.service.AccessPolicyService;
import com.athena.access.service.AccessPolicyService.GrantableUserDto;
import com.athena.access.service.ScopedResourceSupport;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 可见性授权目标检索控制器。
 */
@RestController
@RequestMapping("/api/v1/admin/access")
@Validated
public class AccessGrantTargetController {

    private final AccessPolicyService accessPolicyService;

    public AccessGrantTargetController(AccessPolicyService accessPolicyService) {
        this.accessPolicyService = accessPolicyService;
    }

    @GetMapping("/grantable-users")
    public ResponseEntity<GrantableUserListResponse> searchGrantableUsers(
            @RequestParam(name = "q", required = false) String query,
            @RequestParam(name = "limit", defaultValue = "20") @Min(1) @Max(50) int limit,
            HttpServletRequest request) {
        AuthContext actor = AuthPrecheckFilter.requireAuth(request);
        ScopedResourceSupport.requireAdminOrDeptAdmin(actor);
        List<GrantableUserDto> items =
                accessPolicyService.searchGrantableUsers(actor.user().id(), query, limit);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(new GrantableUserListResponse(items));
    }

    public record GrantableUserListResponse(List<GrantableUserDto> items) {
    }
}
