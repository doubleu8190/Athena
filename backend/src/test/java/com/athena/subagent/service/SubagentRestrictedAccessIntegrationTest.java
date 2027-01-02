package com.athena.subagent.service;

import static com.athena.subagent.SubagentPostgresTestSupport.DEFAULT_NOW;
import static com.athena.subagent.SubagentPostgresTestSupport.authContext;
import static com.athena.subagent.SubagentPostgresTestSupport.seedDepartment;
import static com.athena.subagent.SubagentPostgresTestSupport.seedDeptAdminScope;
import static com.athena.subagent.SubagentPostgresTestSupport.seedUser;
import static com.athena.subagent.SubagentPostgresTestSupport.seedUserDepartment;
import static com.athena.subagent.SubagentPostgresTestSupport.withIsolatedSchema;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.access.controller.AccessGrantTargetController;
import com.athena.access.enums.GrantTargetType;
import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.model.AccessModels.VisibilityGrantInput;
import com.athena.access.model.AccessModels.VisibilityGrantRequestDto;
import com.athena.access.service.AccessPolicyService.GrantableUserDto;
import com.athena.common.PatchField;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.model.SubagentModels.SubagentCreateRequest;
import com.athena.subagent.model.SubagentModels.SubagentResponse;
import com.athena.subagent.model.SubagentModels.SubagentUpdateRequest;
import com.athena.tool.runtime.SubagentToolProvider;
import com.athena.tool.runtime.ToolArgumentsValidator;
import com.athena.tool.runtime.ToolOptions;
import com.athena.tool.runtime.ToolProvider.ToolDescriptor;
import com.athena.tool.runtime.ToolRunView;
import com.athena.web.DomainException;
import com.athena.web.GlobalExceptionHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import java.sql.Timestamp;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * restricted 可见范围与 USER 按人授权真实 PostgreSQL 集成测试（覆盖 T-01~T-22 核心场景）。
 */
class SubagentRestrictedAccessIntegrationTest {

    @Test
    void restrictedSubagentIsolatesRuntimeFromSuperAdminWhileRemainingManageable() throws Exception {
        withIsolatedSchema("subagent_restricted", ctx -> {
            seedDepartment(ctx.jdbc(), "dept_a", "ext_a", "研发部", "/dept_a/", DEFAULT_NOW);
            seedDepartment(ctx.jdbc(), "dept_b", "ext_b", "财务部", "/dept_b/", DEFAULT_NOW);

            seedUser(ctx.jdbc(), "u_super", "super@test.local", UserRole.SUPER_ADMIN, DEFAULT_NOW);
            seedUser(ctx.jdbc(), "u_da", "da@test.local", UserRole.DEPT_ADMIN, DEFAULT_NOW);
            seedUser(ctx.jdbc(), "u_tester", "tester@test.local", UserRole.MEMBER, DEFAULT_NOW);
            seedUser(ctx.jdbc(), "u_other", "other@test.local", UserRole.MEMBER, DEFAULT_NOW);
            ctx.jdbc().update(
                    "UPDATE users SET display_name = ?, employee_no = ? WHERE id = ?",
                    "E2E测试员", "T9001", "u_tester");
            ctx.jdbc().update(
                    "INSERT INTO users (id, email, password_hash, display_name, status, role,"
                            + " auth_provider, created_at, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    "u_disabled",
                    "disabled@test.local",
                    "argon2id_test_placeholder",
                    "已停用",
                    UserStatus.DISABLED.value(),
                    UserRole.MEMBER.value(),
                    AuthProvider.LOCAL.value(),
                    Timestamp.from(DEFAULT_NOW),
                    Timestamp.from(DEFAULT_NOW));

            seedUserDepartment(ctx.jdbc(), "u_tester", "dept_a", true);
            seedUserDepartment(ctx.jdbc(), "u_other", "dept_b", true);
            seedUserDepartment(ctx.jdbc(), "u_da", "dept_a", true);
            seedDeptAdminScope(ctx.jdbc(), "u_da", "dept_a", true, "u_super", DEFAULT_NOW);

            AuthContext superActor = authContext("u_super", "super@test.local", UserRole.SUPER_ADMIN);
            AuthContext deptAdminActor = authContext("u_da", "da@test.local", UserRole.DEPT_ADMIN);

            // T-05: 空授权拦截
            SubagentCreateRequest emptyGrantsReq = new SubagentCreateRequest(
                    "e2e-empty",
                    "空授权测试",
                    "验证空授权拦截",
                    "prompt",
                    null,
                    List.of(),
                    true,
                    null,
                    null,
                    VisibilityScope.RESTRICTED,
                    null,
                    List.of(),
                    com.athena.subagent.enums.SubagentExecutionMode.REACT,
                    null,
                    null);
            DomainException emptyEx = assertThrows(
                    DomainException.class,
                    () -> ctx.subagentService().createSubagent(superActor, emptyGrantsReq));
            assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, emptyEx.getStatus());
            assertEquals("visibility_grants_required", emptyEx.getCode());

            // T-06: restricted 禁止传 owner_department_id
            SubagentCreateRequest withDeptReq = new SubagentCreateRequest(
                    "e2e-with-dept",
                    "归属部门非法测试",
                    "验证禁止归属部门",
                    "prompt",
                    null,
                    List.of(),
                    true,
                    null,
                    null,
                    VisibilityScope.RESTRICTED,
                    "dept_a",
                    List.of(new VisibilityGrantRequestDto(GrantTargetType.USER, "u_tester", false)),
                    com.athena.subagent.enums.SubagentExecutionMode.REACT,
                    null,
                    null);
            DomainException withDeptEx = assertThrows(
                    DomainException.class,
                    () -> ctx.subagentService().createSubagent(superActor, withDeptReq));
            assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, withDeptEx.getStatus());
            assertEquals("owner_department_not_allowed", withDeptEx.getCode());

            // T-07: 停用用户与不存在用户拦截
            SubagentCreateRequest disabledUserReq = new SubagentCreateRequest(
                    "e2e-disabled",
                    "停用用户测试",
                    "验证停用用户拦截",
                    "prompt",
                    null,
                    List.of(),
                    true,
                    null,
                    null,
                    VisibilityScope.RESTRICTED,
                    null,
                    List.of(new VisibilityGrantRequestDto(GrantTargetType.USER, "u_disabled", false)),
                    com.athena.subagent.enums.SubagentExecutionMode.REACT,
                    null,
                    null);
            DomainException disabledEx = assertThrows(
                    DomainException.class,
                    () -> ctx.subagentService().createSubagent(superActor, disabledUserReq));
            assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, disabledEx.getStatus());
            assertEquals("visibility_grant_user_not_found", disabledEx.getCode());

            SubagentCreateRequest missingUserReq = new SubagentCreateRequest(
                    "e2e-missing",
                    "不存在用户测试",
                    "验证不存在用户拦截",
                    "prompt",
                    null,
                    List.of(),
                    true,
                    null,
                    null,
                    VisibilityScope.RESTRICTED,
                    null,
                    List.of(new VisibilityGrantRequestDto(GrantTargetType.USER, "u_nonexistent", false)),
                    com.athena.subagent.enums.SubagentExecutionMode.REACT,
                    null,
                    null);
            DomainException missingEx = assertThrows(
                    DomainException.class,
                    () -> ctx.subagentService().createSubagent(superActor, missingUserReq));
            assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, missingEx.getStatus());
            assertEquals("visibility_grant_user_not_found", missingEx.getCode());

            // T-08: 重复 user 授权拦截
            SubagentCreateRequest duplicateUserReq = new SubagentCreateRequest(
                    "e2e-dup",
                    "重复授权测试",
                    "验证去重拦截",
                    "prompt",
                    null,
                    List.of(),
                    true,
                    null,
                    null,
                    VisibilityScope.RESTRICTED,
                    null,
                    List.of(
                            new VisibilityGrantRequestDto(GrantTargetType.USER, "u_tester", false),
                            new VisibilityGrantRequestDto(GrantTargetType.USER, "u_tester", false)),
                    com.athena.subagent.enums.SubagentExecutionMode.REACT,
                    null,
                    null);
            DomainException dupEx = assertThrows(
                    DomainException.class,
                    () -> ctx.subagentService().createSubagent(superActor, duplicateUserReq));
            assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, dupEx.getStatus());
            assertEquals("visibility_grant_duplicate", dupEx.getCode());

            // T-10: dept_admin 禁止创建 restricted 资源
            SubagentCreateRequest deptAdminRestrictedReq = new SubagentCreateRequest(
                    "e2e-da-restricted",
                    "部门主管越权测试",
                    "禁止创建 restricted",
                    "prompt",
                    null,
                    List.of(),
                    true,
                    null,
                    null,
                    VisibilityScope.RESTRICTED,
                    null,
                    List.of(new VisibilityGrantRequestDto(GrantTargetType.USER, "u_tester", false)),
                    com.athena.subagent.enums.SubagentExecutionMode.REACT,
                    null,
                    null);
            DomainException daEx = assertThrows(
                    DomainException.class,
                    () -> ctx.subagentService().createSubagent(deptAdminActor, deptAdminRestrictedReq));
            assertEquals(HttpStatus.FORBIDDEN, daEx.getStatus());
            assertEquals("permission_denied", daEx.getCode());

            // T-16: 超管创建 restricted Subagent 仅授权 u_tester（includeSubdepartments 强制规范为 false）
            SubagentCreateRequest createReq = new SubagentCreateRequest(
                    "e2e-restricted-agent",
                    "E2E 专用子智能体",
                    "仅授权给测试账号",
                    "你是 E2E 测试子智能体",
                    null,
                    List.of(),
                    true,
                    null,
                    null,
                    VisibilityScope.RESTRICTED,
                    null,
                    List.of(new VisibilityGrantRequestDto(GrantTargetType.USER, "u_tester", true)),
                    com.athena.subagent.enums.SubagentExecutionMode.REACT,
                    null,
                    null);

            SubagentResponse created = ctx.subagentService().createSubagent(superActor, createReq);
            assertEquals(VisibilityScope.RESTRICTED, created.visibilityScope());
            assertNull(created.ownerDepartmentId());
            assertEquals(1, created.visibilityGrants().size());
            assertEquals(GrantTargetType.USER, created.visibilityGrants().get(0).targetType());
            assertEquals("u_tester", created.visibilityGrants().get(0).targetId());
            assertFalse(created.visibilityGrants().get(0).includeSubdepartments());
            assertEquals("E2E测试员", created.visibilityGrants().get(0).targetLabel());
            assertEquals("T9001", created.visibilityGrants().get(0).targetSublabel());

            // T-04: 非管理者访问 restricted 的 404/403 边界
            ResourceAccessTarget restrictedTarget = new ResourceAccessTarget(
                    ResourceType.SUBAGENT, created.id(), VisibilityScope.RESTRICTED, "u_super", null);
            DomainException readableNoManage = assertThrows(
                    DomainException.class,
                    () -> ctx.accessPolicyService().requireManageable(
                            "u_tester", restrictedTarget, "subagent_not_found"));
            assertEquals(HttpStatus.FORBIDDEN, readableNoManage.getStatus());
            assertEquals("permission_denied", readableNoManage.getCode());

            DomainException unreadable = assertThrows(
                    DomainException.class,
                    () -> ctx.accessPolicyService().requireManageable(
                            "u_other", restrictedTarget, "subagent_not_found"));
            assertEquals(HttpStatus.NOT_FOUND, unreadable.getStatus());
            assertEquals("subagent_not_found", unreadable.getCode());

            // T-01 / T-02 / T-17: Service 层与 SubagentToolProvider 运行时隔离
            SubagentToolProvider toolProvider =
                    new SubagentToolProvider(ctx.subagentService(), new ToolArgumentsValidator());
            assertEquals(List.of("e2e-restricted-agent"), listSlugs(ctx.subagentService(), "u_tester"));
            assertTrue(listSlugs(ctx.subagentService(), "u_other").isEmpty());
            assertTrue(listSlugs(ctx.subagentService(), "u_super").isEmpty());

            List<ToolDescriptor> testerTools = toolProvider.listTools(
                    new ToolRunView("u_tester", "ses_1", 0, Set.of(), Set.of(), List.of(), null, null),
                    ToolOptions.DEFAULT);
            List<ToolDescriptor> otherTools = toolProvider.listTools(
                    new ToolRunView("u_other", "ses_2", 0, Set.of(), Set.of(), List.of(), null, null),
                    ToolOptions.DEFAULT);
            List<ToolDescriptor> superTools = toolProvider.listTools(
                    new ToolRunView("u_super", "ses_3", 0, Set.of(), Set.of(), List.of(), null, null),
                    ToolOptions.DEFAULT);
            assertEquals(1, testerTools.size());
            assertTrue(otherTools.isEmpty());
            assertTrue(superTools.isEmpty());

            // T-03 / T-19: 管理端对超管始终可见且可查改
            List<String> managedIds = ctx.subagentService()
                    .listSubagents(superActor, 0, 20, null)
                    .items()
                    .stream()
                    .map(SubagentResponse::id)
                    .toList();
            assertEquals(List.of(created.id()), managedIds);
            assertEquals(created.id(), ctx.subagentService().getSubagent(superActor, created.id()).id());

            // T-21: restricted 局部更新不传 visibility_grants 时保留原授权
            SubagentResponse patchedDesc = ctx.subagentService().updateSubagent(
                    superActor,
                    created.id(),
                    new SubagentUpdateRequest(
                            1,
                            null,
                            null,
                            "更新后的描述",
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            PatchField.absent(),
                            PatchField.absent()));
            assertEquals(VisibilityScope.RESTRICTED, patchedDesc.visibilityScope());
            assertEquals(1, patchedDesc.visibilityGrants().size());
            assertEquals("u_tester", patchedDesc.visibilityGrants().get(0).targetId());

            // T-22: restricted 组合授权（user: u_tester + department: dept_b）
            SubagentResponse combined = ctx.subagentService().updateSubagent(
                    superActor,
                    created.id(),
                    new SubagentUpdateRequest(
                            2,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            VisibilityScope.RESTRICTED,
                            null,
                            List.of(
                                    new VisibilityGrantRequestDto(GrantTargetType.USER, "u_tester", false),
                                    new VisibilityGrantRequestDto(GrantTargetType.DEPARTMENT, "dept_b", false)),
                            null,
                            PatchField.absent(),
                            PatchField.absent()));
            assertEquals(2, combined.visibilityGrants().size());
            assertEquals(List.of("e2e-restricted-agent"), listSlugs(ctx.subagentService(), "u_tester"));
            assertEquals(List.of("e2e-restricted-agent"), listSlugs(ctx.subagentService(), "u_other"));
            assertTrue(listSlugs(ctx.subagentService(), "u_super").isEmpty());

            // T-20: 切换到部门共享再切回 restricted（不传 ownerDepartmentId）自动清空归属部门
            SubagentResponse toDept = ctx.subagentService().updateSubagent(
                    superActor,
                    created.id(),
                    new SubagentUpdateRequest(
                            3,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            VisibilityScope.DEPARTMENT,
                            "dept_a",
                            null,
                            null,
                            PatchField.absent(),
                            PatchField.absent()));
            assertEquals(VisibilityScope.DEPARTMENT, toDept.visibilityScope());
            assertEquals("dept_a", toDept.ownerDepartmentId());

            SubagentResponse backToRestricted = ctx.subagentService().updateSubagent(
                    superActor,
                    created.id(),
                    new SubagentUpdateRequest(
                            4,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            null,
                            VisibilityScope.RESTRICTED,
                            null,
                            List.of(new VisibilityGrantRequestDto(GrantTargetType.USER, "u_tester", false)),
                            null,
                            PatchField.absent(),
                            PatchField.absent()));
            assertEquals(VisibilityScope.RESTRICTED, backToRestricted.visibilityScope());
            assertNull(backToRestricted.ownerDepartmentId());

            ctx.subagentService().deleteSubagent(superActor, created.id());
            assertTrue(listSlugs(ctx.subagentService(), "u_tester").isEmpty());
        });
    }

    @Test
    void deptAdminUserGrantAndGrantableUsersHttpEndpointRespectBoundaries() throws Exception {
        withIsolatedSchema("subagent_grant_search", ctx -> {
            seedDepartment(ctx.jdbc(), "dept_a", "ext_a", "研发部", "/dept_a/", DEFAULT_NOW);
            seedDepartment(ctx.jdbc(), "dept_b", "ext_b", "财务部", "/dept_b/", DEFAULT_NOW);

            seedUser(ctx.jdbc(), "u_super", "super@test.local", UserRole.SUPER_ADMIN, DEFAULT_NOW);
            seedUser(ctx.jdbc(), "u_da", "da@test.local", UserRole.DEPT_ADMIN, DEFAULT_NOW);
            seedUser(ctx.jdbc(), "u_a", "a@test.local", UserRole.MEMBER, DEFAULT_NOW);
            seedUser(ctx.jdbc(), "u_b", "b@test.local", UserRole.MEMBER, DEFAULT_NOW);
            ctx.jdbc().update(
                    "UPDATE users SET display_name = ?, employee_no = ? WHERE id = ?",
                    "研发成员甲", "E1001", "u_a");
            ctx.jdbc().update(
                    "UPDATE users SET display_name = ?, employee_no = ? WHERE id = ?",
                    "财务成员乙", "E2002", "u_b");

            seedUserDepartment(ctx.jdbc(), "u_da", "dept_a", true);
            seedUserDepartment(ctx.jdbc(), "u_a", "dept_a", true);
            seedUserDepartment(ctx.jdbc(), "u_b", "dept_b", true);
            seedDeptAdminScope(ctx.jdbc(), "u_da", "dept_a", true, "u_super", DEFAULT_NOW);

            List<String> superFound = ctx.accessPolicyService()
                    .searchGrantableUsers("u_super", null, 20)
                    .stream()
                    .map(GrantableUserDto::id)
                    .toList();
            assertEquals(4, superFound.size());

            List<String> daFound = ctx.accessPolicyService()
                    .searchGrantableUsers("u_da", null, 20)
                    .stream()
                    .map(GrantableUserDto::id)
                    .toList();
            assertTrue(daFound.contains("u_a"));
            assertFalse(daFound.contains("u_b"));

            // T-09: dept_admin 越界按人授权 403；管辖内允许通过
            DomainException forbidden = assertThrows(
                    DomainException.class,
                    () -> ctx.accessPolicyService().resolveAndValidateVisibility(
                            "u_da",
                            ResourceType.KNOWLEDGE_BASE,
                            VisibilityScope.DEPARTMENT,
                            "dept_a",
                            List.of(new VisibilityGrantInput(GrantTargetType.USER, "u_b", false)),
                            true,
                            null,
                            false));
            assertEquals(HttpStatus.FORBIDDEN, forbidden.getStatus());
            assertEquals("visibility_grant_forbidden", forbidden.getCode());

            var resolved = ctx.accessPolicyService().resolveAndValidateVisibility(
                    "u_da",
                    ResourceType.KNOWLEDGE_BASE,
                    VisibilityScope.DEPARTMENT,
                    "dept_a",
                    List.of(new VisibilityGrantInput(GrantTargetType.USER, "u_a", false)),
                    true,
                    null,
                    false);
            assertEquals(1, resolved.grants().size());
            assertEquals(GrantTargetType.USER, resolved.grants().get(0).targetType());
            assertEquals("u_a", resolved.grants().get(0).targetId());

            // T-11~T-15: MockMvc 验证 GET /api/v1/admin/access/grantable-users
            ObjectMapper mapper = new ObjectMapper().setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
            AccessGrantTargetController controller = new AccessGrantTargetController(ctx.accessPolicyService());
            MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller)
                    .setControllerAdvice(new GlobalExceptionHandler())
                    .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                    .build();

            AuthContext superActor = authContext("u_super", "super@test.local", UserRole.SUPER_ADMIN);
            AuthContext daActor = authContext("u_da", "da@test.local", UserRole.DEPT_ADMIN);
            AuthContext memberActor = authContext("u_a", "a@test.local", UserRole.MEMBER);

            mockMvc.perform(get("/api/v1/admin/access/grantable-users")
                            .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, superActor))
                    .andExpect(status().isOk())
                    .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                    .andExpect(jsonPath("$.items.length()").value(4));

            mockMvc.perform(get("/api/v1/admin/access/grantable-users")
                            .param("q", "E2002")
                            .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, superActor))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items.length()").value(1))
                    .andExpect(jsonPath("$.items[0].id").value("u_b"));

            mockMvc.perform(get("/api/v1/admin/access/grantable-users")
                            .param("q", "E2002")
                            .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, daActor))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items.length()").value(0));

            mockMvc.perform(get("/api/v1/admin/access/grantable-users")
                            .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, memberActor))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.detail").value("admin_required"));

            mockMvc.perform(get("/api/v1/admin/access/grantable-users")
                            .param("limit", "2")
                            .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, superActor))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items.length()").value(2));
        });
    }

    private static List<String> listSlugs(SubagentService subagentService, String userId) {
        return subagentService.listEnabledSubagentsForUser(userId)
                .stream()
                .map(SubagentEntity::getSlug)
                .toList();
    }
}
