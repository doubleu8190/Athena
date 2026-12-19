package com.athena.org.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.groups.Tuple.tuple;

import com.athena.org.OrgPostgresTestSupport;
import com.athena.org.entity.UserEntity;
import com.athena.org.enums.DepartmentStatus;
import com.athena.org.model.OrgModels.DepartmentListResponse;
import com.athena.org.model.OrgModels.ManagedDepartmentInput;
import com.athena.org.model.OrgModels.OrgUserListResponse;
import com.athena.org.model.OrgModels.OrgUserResponse;
import com.athena.org.model.OrgModels.UserOrgMembership;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.web.DomainException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class OrgServiceTest {

    private static final Instant NOW = OrgPostgresTestSupport.DEFAULT_NOW;

    private static AuthContext authContext(String userId, String sessionId, UserRole role) {
        return new AuthContext(
                new AuthUser(
                        userId,
                        userId + "@corp.com",
                        userId,
                        UserStatus.ACTIVE,
                        role,
                        AuthProvider.LOCAL,
                        null,
                        null,
                        NOW,
                        NOW),
                sessionId);
    }

    @Test
    void requireActiveSuperAdmin_rejectsNullActorOrMissingSessionOrNonSuperAdmin()
            throws Exception {
        OrgPostgresTestSupport.withIsolatedSchema(
                "org_svc_auth",
                ctx -> {
                    OrgService service = ctx.orgService();
                    assertThatThrownBy(() -> service.listDepartments(null, false))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("admin_required")
                            .extracting(e -> ((DomainException) e).getStatus())
                            .isEqualTo(HttpStatus.FORBIDDEN);

                    AuthContext noSession = authContext("usr_super", null, UserRole.SUPER_ADMIN);
                    assertThatThrownBy(() -> service.listDepartments(noSession, false))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("admin_required");

                    // 会话不存在于 auth_sessions 表
                    AuthContext missingSession =
                            authContext("usr_super", "ses_missing", UserRole.SUPER_ADMIN);
                    assertThatThrownBy(() -> service.listDepartments(missingSession, false))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("admin_required");

                    // 会话存在但用户仅为 member
                    OrgPostgresTestSupport.seedUser(
                            ctx,
                            "usr_member",
                            "member@corp.com",
                            "Member",
                            UserRole.MEMBER,
                            UserStatus.ACTIVE,
                            AuthProvider.LOCAL,
                            null);
                    OrgPostgresTestSupport.seedActiveSession(ctx, "ses_member", "usr_member");
                    AuthContext memberActor = authContext("usr_member", "ses_member", UserRole.MEMBER);
                    assertThatThrownBy(() -> service.listDepartments(memberActor, false))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("admin_required");
                });
    }

    @Test
    void listDepartments_returnsActiveUserCountsAndHandlesDefaultOrderIndex() throws Exception {
        OrgPostgresTestSupport.withIsolatedSchema(
                "org_svc_depts",
                ctx -> {
                    AuthContext actor =
                            OrgPostgresTestSupport.seedActiveSuperAdmin(
                                    ctx, "usr_super", "ses_super");
                    OrgPostgresTestSupport.seedDepartment(
                            ctx,
                            "dept_root",
                            "ext_root",
                            null,
                            "总部",
                            "/dept_root/",
                            0,
                            DepartmentStatus.ACTIVE);
                    OrgPostgresTestSupport.seedDepartment(
                            ctx,
                            "dept_archived",
                            "ext_arch",
                            null,
                            "历史部",
                            "/dept_archived/",
                            2,
                            DepartmentStatus.ARCHIVED);
                    OrgPostgresTestSupport.seedUser(
                            ctx,
                            "usr_disabled",
                            "dis@corp.com",
                            "Disabled",
                            UserRole.MEMBER,
                            UserStatus.DISABLED,
                            AuthProvider.LOCAL,
                            null);
                    OrgPostgresTestSupport.seedUserDepartment(ctx, "usr_super", "dept_root", true);
                    OrgPostgresTestSupport.seedUserDepartment(
                            ctx, "usr_disabled", "dept_root", true);

                    DepartmentListResponse activeOnly =
                            ctx.orgService().listDepartments(actor, false);
                    assertThat(activeOnly.items()).hasSize(1);
                    assertThat(activeOnly.items().get(0).id()).isEqualTo("dept_root");
                    assertThat(activeOnly.items().get(0).sortOrder()).isZero();
                    assertThat(activeOnly.items().get(0).userCount()).isEqualTo(1L);

                    DepartmentListResponse withArchived =
                            ctx.orgService().listDepartments(actor, true);
                    assertThat(withArchived.items()).hasSize(2);
                });
    }

    @Test
    void listDepartments_whenNoMemberships_returnsZeroCounts() throws Exception {
        OrgPostgresTestSupport.withIsolatedSchema(
                "org_svc_depts_zero",
                ctx -> {
                    AuthContext actor =
                            OrgPostgresTestSupport.seedActiveSuperAdmin(
                                    ctx, "usr_super", "ses_super");
                    OrgPostgresTestSupport.seedDepartment(
                            ctx,
                            "dept_empty",
                            "ext_empty",
                            null,
                            "空部门",
                            "/dept_empty/",
                            1,
                            DepartmentStatus.ACTIVE);

                    DepartmentListResponse resp = ctx.orgService().listDepartments(actor, false);
                    assertThat(resp.items()).hasSize(1);
                    assertThat(resp.items().get(0).userCount()).isZero();
                });
    }

    @Test
    void listDepartments_groupsActiveMembersByDepartmentExcludingDisabledAndDeletedUsers()
            throws Exception {
        OrgPostgresTestSupport.withIsolatedSchema(
                "org_svc_depts_group",
                ctx -> {
                    AuthContext actor =
                            OrgPostgresTestSupport.seedActiveSuperAdmin(
                                    ctx, "usr_super", "ses_super");
                    OrgPostgresTestSupport.seedDepartment(
                            ctx,
                            "dept_ops",
                            "ext_ops",
                            null,
                            "运营部",
                            "/dept_ops/",
                            1,
                            DepartmentStatus.ACTIVE);
                    OrgPostgresTestSupport.seedDepartment(
                            ctx,
                            "dept_sales",
                            "ext_sales",
                            null,
                            "销售部",
                            "/dept_sales/",
                            2,
                            DepartmentStatus.ACTIVE);
                    OrgPostgresTestSupport.seedDepartment(
                            ctx,
                            "dept_history",
                            "ext_history",
                            null,
                            "历史部门",
                            "/dept_history/",
                            3,
                            DepartmentStatus.ARCHIVED);
                    OrgPostgresTestSupport.seedUser(
                            ctx,
                            "usr_a",
                            "a@corp.com",
                            "甲",
                            UserRole.MEMBER,
                            UserStatus.ACTIVE,
                            AuthProvider.LOCAL,
                            null);
                    OrgPostgresTestSupport.seedUser(
                            ctx,
                            "usr_b",
                            "b@corp.com",
                            "乙",
                            UserRole.MEMBER,
                            UserStatus.ACTIVE,
                            AuthProvider.LOCAL,
                            null);
                    OrgPostgresTestSupport.seedUser(
                            ctx,
                            "usr_disabled",
                            "disabled@corp.com",
                            "停用",
                            UserRole.MEMBER,
                            UserStatus.DISABLED,
                            AuthProvider.LOCAL,
                            null);
                    OrgPostgresTestSupport.seedUser(
                            ctx,
                            "usr_deleted",
                            "deleted@corp.com",
                            "已删除",
                            UserRole.MEMBER,
                            UserStatus.ACTIVE,
                            AuthProvider.LOCAL,
                            null);
                    OrgPostgresTestSupport.seedUser(
                            ctx,
                            "usr_history",
                            "history@corp.com",
                            "历史成员",
                            UserRole.MEMBER,
                            UserStatus.ACTIVE,
                            AuthProvider.LOCAL,
                            null);
                    ctx.jdbc()
                            .update(
                                    "UPDATE users SET deleted_at = ? WHERE id = ?",
                                    Timestamp.from(ctx.clock().instant()),
                                    "usr_deleted");

                    OrgPostgresTestSupport.seedUserDepartment(ctx, "usr_a", "dept_ops", true);
                    OrgPostgresTestSupport.seedUserDepartment(ctx, "usr_a", "dept_sales", false);
                    OrgPostgresTestSupport.seedUserDepartment(ctx, "usr_b", "dept_ops", true);
                    OrgPostgresTestSupport.seedUserDepartment(
                            ctx, "usr_disabled", "dept_ops", true);
                    OrgPostgresTestSupport.seedUserDepartment(
                            ctx, "usr_deleted", "dept_sales", true);
                    OrgPostgresTestSupport.seedUserDepartment(
                            ctx, "usr_deleted", "dept_history", true);
                    OrgPostgresTestSupport.seedUserDepartment(
                            ctx, "usr_history", "dept_history", true);

                    DepartmentListResponse activeOnly =
                            ctx.orgService().listDepartments(actor, false);
                    assertThat(activeOnly.items())
                            .extracting(item -> item.id(), item -> item.userCount())
                            .containsExactly(
                                    tuple("dept_ops", 2L), tuple("dept_sales", 1L));

                    DepartmentListResponse withArchived =
                            ctx.orgService().listDepartments(actor, true);
                    assertThat(withArchived.items())
                            .extracting(item -> item.id(), item -> item.userCount())
                            .containsExactly(
                                    tuple("dept_history", 1L),
                                    tuple("dept_ops", 2L),
                                    tuple("dept_sales", 1L));
                });
    }

    @Test
    void listUsers_returnsEmptyWhenDepartmentNotFoundOrNoMemberships() throws Exception {
        OrgPostgresTestSupport.withIsolatedSchema(
                "org_svc_users_empty",
                ctx -> {
                    AuthContext actor =
                            OrgPostgresTestSupport.seedActiveSuperAdmin(
                                    ctx, "usr_super", "ses_super");
                    OrgPostgresTestSupport.seedDepartment(
                            ctx,
                            "dept_empty",
                            "ext_empty",
                            null,
                            "空部门",
                            "/dept_empty/",
                            1,
                            DepartmentStatus.ACTIVE);

                    OrgUserListResponse notFound =
                            ctx.orgService()
                                    .listUsers(actor, "dept_missing", true, null, null, null, 1, 20);
                    assertThat(notFound.items()).isEmpty();
                    assertThat(notFound.total()).isZero();

                    OrgUserListResponse noMembers =
                            ctx.orgService()
                                    .listUsers(actor, "dept_empty", true, null, null, null, 1, 20);
                    assertThat(noMembers.items()).isEmpty();
                    assertThat(noMembers.total()).isZero();
                });
    }

    @Test
    void listUsers_supportsAllFiltersAndLoadsOrgRelations() throws Exception {
        OrgPostgresTestSupport.withIsolatedSchema(
                "org_svc_users_filter",
                ctx -> {
                    AuthContext actor =
                            OrgPostgresTestSupport.seedActiveSuperAdmin(
                                    ctx, "usr_super", "ses_super");
                    OrgPostgresTestSupport.seedDepartment(
                            ctx,
                            "dept_rd",
                            "ext_rd",
                            null,
                            "研发部",
                            "/dept_rd/",
                            1,
                            DepartmentStatus.ACTIVE);
                    OrgPostgresTestSupport.seedDepartment(
                            ctx,
                            "dept_platform",
                            "ext_plat",
                            "dept_rd",
                            "平台组",
                            "/dept_rd/dept_platform/",
                            2,
                            DepartmentStatus.ACTIVE);
                    OrgPostgresTestSupport.seedUser(
                            ctx,
                            "usr_lead",
                            "lead@corp.com",
                            "研发主管",
                            UserRole.DEPT_ADMIN,
                            UserStatus.ACTIVE,
                            AuthProvider.LOCAL,
                            "E100");
                    OrgPostgresTestSupport.seedUserDepartment(
                            ctx, "usr_lead", "dept_platform", true);
                    OrgPostgresTestSupport.seedDeptAdminScope(ctx, "usr_lead", "dept_rd", true);

                    OrgUserListResponse resp =
                            ctx.orgService()
                                    .listUsers(
                                            actor,
                                            "dept_rd",
                                            true,
                                            "dept_admin",
                                            "active",
                                            "E100",
                                            1,
                                            20);
                    assertThat(resp.total()).isEqualTo(1L);
                    assertThat(resp.items()).hasSize(1);
                    OrgUserResponse u = resp.items().get(0);
                    assertThat(u.id()).isEqualTo("usr_lead");
                    assertThat(u.departments()).hasSize(1);
                    assertThat(u.departments().get(0).id()).isEqualTo("dept_platform");
                    assertThat(u.managedDepartmentIds()).containsExactly("dept_rd");
                });
    }

    @Test
    void listUsers_withoutSubdepartmentsAndZeroTotalAndInvalidFilters() throws Exception {
        OrgPostgresTestSupport.withIsolatedSchema(
                "org_svc_users_nosub",
                ctx -> {
                    AuthContext actor =
                            OrgPostgresTestSupport.seedActiveSuperAdmin(
                                    ctx, "usr_super", "ses_super");
                    OrgPostgresTestSupport.seedDepartment(
                            ctx,
                            "dept_rd",
                            "ext_rd",
                            null,
                            "研发部",
                            "/dept_rd/",
                            1,
                            DepartmentStatus.ACTIVE);
                    OrgPostgresTestSupport.seedDepartment(
                            ctx,
                            "dept_platform",
                            "ext_plat",
                            "dept_rd",
                            "平台组",
                            "/dept_rd/dept_platform/",
                            2,
                            DepartmentStatus.ACTIVE);
                    OrgPostgresTestSupport.seedUser(
                            ctx,
                            "usr_sub",
                            "sub@corp.com",
                            "子部门员工",
                            UserRole.MEMBER,
                            UserStatus.ACTIVE,
                            AuthProvider.LOCAL,
                            "E200");
                    OrgPostgresTestSupport.seedUserDepartment(
                            ctx, "usr_sub", "dept_platform", true);

                    // 不包含子部门时 dept_rd 下查不到仅在 dept_platform 的员工
                    OrgUserListResponse directOnly =
                            ctx.orgService()
                                    .listUsers(actor, "dept_rd", false, null, null, null, 1, 20);
                    assertThat(directOnly.total()).isZero();
                    assertThat(directOnly.items()).isEmpty();

                    assertThatThrownBy(
                                    () ->
                                            ctx.orgService()
                                                    .listUsers(
                                                            actor,
                                                            null,
                                                            true,
                                                            "bad_role",
                                                            null,
                                                            null,
                                                            1,
                                                            20))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("user_role_invalid");

                    assertThatThrownBy(
                                    () ->
                                            ctx.orgService()
                                                    .listUsers(
                                                            actor,
                                                            null,
                                                            true,
                                                            null,
                                                            "bad_status",
                                                            null,
                                                            1,
                                                            20))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("user_status_invalid");
                });
    }

    @Test
    void updateUserRole_validatesRoleScopesDepartmentAndUserExistence() throws Exception {
        OrgPostgresTestSupport.withIsolatedSchema(
                "org_svc_role_val",
                ctx -> {
                    AuthContext actor =
                            OrgPostgresTestSupport.seedActiveSuperAdmin(
                                    ctx, "usr_super", "ses_super");
                    OrgPostgresTestSupport.seedDepartment(
                            ctx,
                            "dept_rd",
                            "ext_rd",
                            null,
                            "研发部",
                            "/dept_rd/",
                            1,
                            DepartmentStatus.ACTIVE);

                    assertThatThrownBy(
                                    () ->
                                            ctx.orgService()
                                                    .updateUserRole(actor, "usr_x", null, List.of()))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("user_role_invalid");

                    assertThatThrownBy(
                                    () ->
                                            ctx.orgService()
                                                    .updateUserRole(
                                                            actor,
                                                            "usr_x",
                                                            UserRole.DEPT_ADMIN,
                                                            List.of()))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("dept_admin_departments_required");

                    assertThatThrownBy(
                                    () ->
                                            ctx.orgService()
                                                    .updateUserRole(
                                                            actor,
                                                            "usr_x",
                                                            UserRole.DEPT_ADMIN,
                                                            List.of(
                                                                    new ManagedDepartmentInput(
                                                                            "dept_rd", true),
                                                                    new ManagedDepartmentInput(
                                                                            "dept_rd", false))))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("duplicate_department_scope");

                    assertThatThrownBy(
                                    () ->
                                            ctx.orgService()
                                                    .updateUserRole(
                                                            actor,
                                                            "usr_x",
                                                            UserRole.DEPT_ADMIN,
                                                            List.of(
                                                                    new ManagedDepartmentInput(
                                                                            "dept_missing", true))))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("department_not_found");

                    assertThatThrownBy(
                                    () ->
                                            ctx.orgService()
                                                    .updateUserRole(
                                                            actor,
                                                            "usr_missing",
                                                            UserRole.MEMBER,
                                                            List.of()))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("user_not_found")
                            .extracting(e -> ((DomainException) e).getStatus())
                            .isEqualTo(HttpStatus.NOT_FOUND);
                });
    }

    @Test
    void updateUserRole_protectsLastActiveSuperAdmin() throws Exception {
        OrgPostgresTestSupport.withIsolatedSchema(
                "org_svc_role_last",
                ctx -> {
                    AuthContext actor =
                            OrgPostgresTestSupport.seedActiveSuperAdmin(
                                    ctx, "usr_super", "ses_super");

                    assertThatThrownBy(
                                    () ->
                                            ctx.orgService()
                                                    .updateUserRole(
                                                            actor,
                                                            "usr_super",
                                                            UserRole.MEMBER,
                                                            List.of()))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("last_super_admin_protected")
                            .extracting(e -> ((DomainException) e).getStatus())
                            .isEqualTo(HttpStatus.CONFLICT);
                });
    }

    @Test
    void updateUserRole_succeedsForDeptAdminAndDemotesSuperAdminWhenAnotherExists()
            throws Exception {
        OrgPostgresTestSupport.withIsolatedSchema(
                "org_svc_role_ok",
                ctx -> {
                    AuthContext actor =
                            OrgPostgresTestSupport.seedActiveSuperAdmin(
                                    ctx, "usr_super", "ses_super");
                    OrgPostgresTestSupport.seedUser(
                            ctx,
                            "usr_super2",
                            "super2@corp.com",
                            "Super 2",
                            UserRole.SUPER_ADMIN,
                            UserStatus.ACTIVE,
                            AuthProvider.LOCAL,
                            null);
                    OrgPostgresTestSupport.seedDepartment(
                            ctx,
                            "dept_rd",
                            "ext_rd",
                            null,
                            "研发部",
                            "/dept_rd/",
                            1,
                            DepartmentStatus.ACTIVE);

                    OrgUserResponse demoted =
                            ctx.orgService()
                                    .updateUserRole(
                                            actor,
                                            "usr_super2",
                                            UserRole.DEPT_ADMIN,
                                            List.of(new ManagedDepartmentInput("dept_rd", true)));
                    assertThat(demoted.role()).isEqualTo(UserRole.DEPT_ADMIN);
                    assertThat(demoted.managedDepartmentIds()).containsExactly("dept_rd");
                });
    }

    @Test
    void updateUserStatus_validatesAndProtectsLastSuperAdminAndRevokesSessionsOnDisable()
            throws Exception {
        OrgPostgresTestSupport.withIsolatedSchema(
                "org_svc_status",
                ctx -> {
                    AuthContext actor =
                            OrgPostgresTestSupport.seedActiveSuperAdmin(
                                    ctx, "usr_super", "ses_super");
                    OrgPostgresTestSupport.seedUser(
                            ctx,
                            "usr_member",
                            "member@corp.com",
                            "Member",
                            UserRole.MEMBER,
                            UserStatus.ACTIVE,
                            AuthProvider.LOCAL,
                            null);
                    OrgPostgresTestSupport.seedActiveSession(ctx, "ses_m1", "usr_member");
                    OrgPostgresTestSupport.seedActiveSession(ctx, "ses_m2", "usr_member");

                    assertThatThrownBy(
                                    () ->
                                            ctx.orgService()
                                                    .updateUserStatus(actor, "usr_member", null))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("user_status_invalid");

                    assertThatThrownBy(
                                    () ->
                                            ctx.orgService()
                                                    .updateUserStatus(
                                                            actor,
                                                            "usr_super",
                                                            UserStatus.DISABLED))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("last_super_admin_protected");

                    OrgUserResponse disabled =
                            ctx.orgService()
                                    .updateUserStatus(actor, "usr_member", UserStatus.DISABLED);
                    assertThat(disabled.status()).isEqualTo(UserStatus.DISABLED);
                    // 真实 auth_sessions 会话已同事务吊销
                    assertThat(ctx.authSessionPort().isSessionActive("usr_member", "ses_m1", NOW))
                            .isFalse();
                    assertThat(ctx.authSessionPort().isSessionActive("usr_member", "ses_m2", NOW))
                            .isFalse();
                });
    }

    @Test
    void getUserOrgMembership_andListActiveMockUsers() throws Exception {
        OrgPostgresTestSupport.withIsolatedSchema(
                "org_svc_membership",
                ctx -> {
                    OrgPostgresTestSupport.seedDepartment(
                            ctx,
                            "dept_fin",
                            "mock_dept_fin",
                            null,
                            "财务部",
                            "/dept_fin/",
                            1,
                            DepartmentStatus.ACTIVE);
                    OrgPostgresTestSupport.seedUser(
                            ctx,
                            "mock_fin_admin",
                            "fin@mock.local",
                            "财务主管",
                            UserRole.DEPT_ADMIN,
                            UserStatus.ACTIVE,
                            AuthProvider.MOCK,
                            "MOCK002");
                    OrgPostgresTestSupport.seedUserDepartment(
                            ctx, "mock_fin_admin", "dept_fin", true);
                    OrgPostgresTestSupport.seedDeptAdminScope(
                            ctx, "mock_fin_admin", "dept_fin", true);
                    OrgPostgresTestSupport.seedUser(
                            ctx,
                            "usr_local",
                            "local@corp.com",
                            "本地员工",
                            UserRole.SUPER_ADMIN,
                            UserStatus.ACTIVE,
                            AuthProvider.LOCAL,
                            "LOCAL001");

                    UserOrgMembership membership =
                            ctx.orgService().getUserOrgMembership("mock_fin_admin");
                    assertThat(membership.departments()).hasSize(1);
                    assertThat(membership.managedDepartmentIds()).containsExactly("dept_fin");

                    List<OrgUserResponse> mockUsers = ctx.orgService().listActiveMockUsers();
                    assertThat(mockUsers).hasSize(1);
                    assertThat(mockUsers.get(0).id()).isEqualTo("mock_fin_admin");

                    List<OrgUserResponse> allAccounts = ctx.orgService().listActiveAccounts();
                    assertThat(allAccounts)
                            .extracting(OrgUserResponse::id)
                            .containsExactlyInAnyOrder("mock_fin_admin", "usr_local");
                });
    }

    @Test
    void getUserOrgMembership_returnsOnlyActiveDepartmentsAndScopes() throws Exception {
        OrgPostgresTestSupport.withIsolatedSchema(
                "org_svc_membership_active",
                ctx -> {
                    OrgPostgresTestSupport.seedDepartment(
                            ctx,
                            "dept_primary",
                            "ext_primary",
                            null,
                            "主部门",
                            "/dept_primary/",
                            1,
                            DepartmentStatus.ACTIVE);
                    OrgPostgresTestSupport.seedDepartment(
                            ctx,
                            "dept_secondary",
                            "ext_secondary",
                            null,
                            "兼岗部门",
                            "/dept_secondary/",
                            2,
                            DepartmentStatus.ACTIVE);
                    OrgPostgresTestSupport.seedDepartment(
                            ctx,
                            "dept_archived",
                            "ext_archived",
                            null,
                            "撤销部门",
                            "/dept_archived/",
                            3,
                            DepartmentStatus.ARCHIVED);
                    OrgPostgresTestSupport.seedUser(
                            ctx,
                            "usr_multi",
                            "multi@corp.com",
                            "多部门主管",
                            UserRole.DEPT_ADMIN,
                            UserStatus.ACTIVE,
                            AuthProvider.LOCAL,
                            null);
                    OrgPostgresTestSupport.seedUserDepartment(
                            ctx, "usr_multi", "dept_primary", true);
                    OrgPostgresTestSupport.seedUserDepartment(
                            ctx, "usr_multi", "dept_secondary", false);
                    OrgPostgresTestSupport.seedUserDepartment(
                            ctx, "usr_multi", "dept_archived", false);
                    OrgPostgresTestSupport.seedDeptAdminScope(
                            ctx, "usr_multi", "dept_primary", true);
                    OrgPostgresTestSupport.seedDeptAdminScope(
                            ctx, "usr_multi", "dept_secondary", false);
                    OrgPostgresTestSupport.seedDeptAdminScope(
                            ctx, "usr_multi", "dept_archived", true);

                    UserOrgMembership membership =
                            ctx.orgService().getUserOrgMembership("usr_multi");
                    assertThat(membership.departments())
                            .extracting(item -> item.id(), item -> item.primaryDepartment())
                            .containsExactly(
                                    tuple("dept_primary", true), tuple("dept_secondary", false));
                    assertThat(membership.managedDepartmentIds())
                            .containsExactly("dept_primary", "dept_secondary");

                    OrgPostgresTestSupport.seedUser(
                            ctx,
                            "usr_archived_only",
                            "archived@corp.com",
                            "仅撤销部门",
                            UserRole.MEMBER,
                            UserStatus.ACTIVE,
                            AuthProvider.LOCAL,
                            null);
                    OrgPostgresTestSupport.seedUserDepartment(
                            ctx, "usr_archived_only", "dept_archived", true);
                    UserOrgMembership archivedOnly =
                            ctx.orgService().getUserOrgMembership("usr_archived_only");
                    assertThat(archivedOnly.departments()).isEmpty();
                    assertThat(archivedOnly.managedDepartmentIds()).isEmpty();
                });
    }

    @Test
    void requireActiveSuperAdmin_usesSingleJoinQueryAndRejectsInactiveUserOrSession()
            throws Exception {
        OrgPostgresTestSupport.withIsolatedSchema(
                "org_svc_admin_join",
                ctx -> {
                    AuthContext actor =
                            OrgPostgresTestSupport.seedActiveSuperAdmin(
                                    ctx, "usr_super", "ses_super");
                    ctx.statementCounter().reset();

                    assertThat(ctx.orgService().listDepartments(actor, false)).isNotNull();
                    assertThat(
                                    ctx.statementCounter()
                                            .count(
                                                    "com.athena.org.mapper.UserMapper"
                                                            + ".selectActiveUserBySession"))
                            .isEqualTo(1L);
                    assertThat(
                                    ctx.statementCounter()
                                            .count("com.athena.org.mapper.UserMapper.selectOne"))
                            .isZero();
                    assertThat(
                                    ctx.statementCounter()
                                            .count(
                                                    "com.athena.auth.mapper.AuthSessionMapper.selectOne"))
                            .isZero();

                    ctx.jdbc().update("UPDATE users SET status = 'disabled' WHERE id = ?", "usr_super");
                    assertThatThrownBy(() -> ctx.orgService().listDepartments(actor, false))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("admin_required")
                            .extracting(e -> ((DomainException) e).getStatus())
                            .isEqualTo(HttpStatus.FORBIDDEN);

                    ctx.jdbc()
                            .update(
                                    "UPDATE users SET status = 'active', deleted_at = ? WHERE id = ?",
                                    Timestamp.from(NOW),
                                    "usr_super");
                    assertThatThrownBy(() -> ctx.orgService().listDepartments(actor, false))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("admin_required");

                    ctx.jdbc().update("UPDATE users SET deleted_at = NULL WHERE id = ?", "usr_super");
                    ctx.jdbc()
                            .update(
                                    "UPDATE auth_sessions SET revoked_at = ? WHERE id = ?",
                                    Timestamp.from(NOW),
                                    "ses_super");
                    assertThatThrownBy(() -> ctx.orgService().listDepartments(actor, false))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("admin_required");

                    ctx.jdbc()
                            .update(
                                    "UPDATE auth_sessions SET revoked_at = NULL, expires_at = ?"
                                            + " WHERE id = ?",
                                    Timestamp.from(NOW),
                                    "ses_super");
                    assertThatThrownBy(() -> ctx.orgService().listDepartments(actor, false))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("admin_required");
                });
    }

}
