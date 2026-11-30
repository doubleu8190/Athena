package com.athena.org.controller;

import com.athena.org.model.OrgModels.DepartmentListResponse;
import com.athena.org.model.OrgModels.FeishuSyncResponse;
import com.athena.org.model.OrgModels.OrgUserListResponse;
import com.athena.org.model.OrgModels.OrgUserResponse;
import com.athena.org.model.OrgModels.UpdateUserRoleRequest;
import com.athena.org.model.OrgModels.UpdateUserStatusRequest;
import com.athena.security.model.AuthContext;
import com.athena.security.filter.AuthPrecheckFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import com.athena.org.model.OrgModels;
import com.athena.org.service.OrgService;

/**
 * 超级管理员专属组织树、用户角色分权与飞书通讯录同步 HTTP 接口（/api/v1/admin/org）。
 */
@RestController
@RequestMapping("/api/v1/admin/org")
@Validated
public class OrgController {

    private final OrgService orgService;

    public OrgController(OrgService orgService) {
        this.orgService = orgService;
    }

    @GetMapping("/departments")
    public ResponseEntity<DepartmentListResponse> listDepartments(
            @RequestParam(name = "include_archived", defaultValue = "false") boolean includeArchived,
            HttpServletRequest request) {
        AuthContext actor = AuthPrecheckFilter.requireAuth(request);
        DepartmentListResponse body = orgService.listDepartments(actor, includeArchived);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(body);
    }

    @GetMapping("/users")
    public ResponseEntity<OrgUserListResponse> listUsers(
            @RequestParam(name = "department_id", required = false) String departmentId,
            @RequestParam(name = "include_subdepartments", defaultValue = "true")
                    boolean includeSubdepartments,
            @RequestParam(name = "role", required = false) String role,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "q", required = false) String query,
            @RequestParam(name = "page", defaultValue = "1") @Min(1) int page,
            @RequestParam(name = "page_size", defaultValue = "20") @Min(1) @Max(100) int pageSize,
            HttpServletRequest request) {
        AuthContext actor = AuthPrecheckFilter.requireAuth(request);
        OrgUserListResponse body = orgService.listUsers(
                actor, departmentId, includeSubdepartments, role, status, query, page, pageSize);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(body);
    }

    @PutMapping("/users/{user_id}/role")
    public ResponseEntity<OrgUserResponse> updateUserRole(
            @PathVariable("user_id") @Size(min = 1, max = 128) String userId,
            @Valid @RequestBody UpdateUserRoleRequest body,
            HttpServletRequest request) {
        AuthContext actor = AuthPrecheckFilter.requireAuth(request);
        List<OrgModels.ManagedDepartmentInput> scopes =
                body.managedDepartments() != null ? body.managedDepartments() : List.of();
        OrgUserResponse updated = orgService.updateUserRole(actor, userId, body.role(), scopes);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(updated);
    }

    @PutMapping("/users/{user_id}/status")
    public ResponseEntity<OrgUserResponse> updateUserStatus(
            @PathVariable("user_id") @Size(min = 1, max = 128) String userId,
            @Valid @RequestBody UpdateUserStatusRequest body,
            HttpServletRequest request) {
        AuthContext actor = AuthPrecheckFilter.requireAuth(request);
        OrgUserResponse updated = orgService.updateUserStatus(actor, userId, body.status());
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(updated);
    }

    @PostMapping("/sync")
    public ResponseEntity<FeishuSyncResponse> syncFromFeishu(HttpServletRequest request) {
        AuthContext actor = AuthPrecheckFilter.requireAuth(request);
        FeishuSyncResponse summary = orgService.syncFromFeishu(actor);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(summary);
    }
}
