package com.athena.org.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.groups.Tuple.tuple;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

import com.athena.config.TestProperties;
import com.athena.org.OrgPostgresTestSupport;
import com.athena.org.client.FeishuClient;
import com.athena.org.entity.DepartmentEntity;
import com.athena.org.entity.UserEntity;
import com.athena.org.enums.DepartmentStatus;
import com.athena.org.model.OrgModels.DepartmentListResponse;
import com.athena.org.model.OrgModels.FeishuSyncResponse;
import com.athena.org.model.OrgModels.ManagedDepartmentInput;
import com.athena.org.model.OrgModels.OrgUserListResponse;
import com.athena.org.model.OrgModels.OrgUserResponse;
import com.athena.org.model.OrgModels.RemoteDepartment;
import com.athena.org.model.OrgModels.RemoteEmployee;
import com.athena.org.model.OrgModels.UserOrgMembership;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.web.DomainException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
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
                            null,
                            null,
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
                            null,
                            null,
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
                            null,
                            null,
                            null);
                    OrgPostgresTestSupport.seedUser(
                            ctx,
                            "usr_b",
                            "b@corp.com",
                            "乙",
                            UserRole.MEMBER,
                            UserStatus.ACTIVE,
                            AuthProvider.LOCAL,
                            null,
                            null,
                            null);
                    OrgPostgresTestSupport.seedUser(
                            ctx,
                            "usr_disabled",
                            "disabled@corp.com",
                            "停用",
                            UserRole.MEMBER,
                            UserStatus.DISABLED,
                            AuthProvider.LOCAL,
                            null,
                            null,
                            null);
                    OrgPostgresTestSupport.seedUser(
                            ctx,
                            "usr_deleted",
                            "deleted@corp.com",
                            "已删除",
                            UserRole.MEMBER,
                            UserStatus.ACTIVE,
                            AuthProvider.LOCAL,
                            null,
                            null,
                            null);
                    OrgPostgresTestSupport.seedUser(
                            ctx,
                            "usr_history",
                            "history@corp.com",
                            "历史成员",
                            UserRole.MEMBER,
                            UserStatus.ACTIVE,
                            AuthProvider.LOCAL,
                            null,
                            null,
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
                            "E100",
                            null,
                            null);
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
                            "E200",
                            null,
                            null);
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
                            null,
                            null,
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
                            null,
                            null,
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
                            "MOCK002",
                            null,
                            null);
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
                            "LOCAL001",
                            null,
                            null);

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
                            null,
                            null,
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
                            null,
                            null,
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
    void validateAndOrderDepartments_ordersParentsBeforeChildrenAndTruncatesLongNames() {
        String longName = "部".repeat(150);
        List<RemoteDepartment> input =
                List.of(
                        new RemoteDepartment("d_child", "d_root", longName, 1, false),
                        new RemoteDepartment("d_deleted", "0", "已删", 1, true),
                        new RemoteDepartment("d_root", "0", "  ", 2, false));

        List<RemoteDepartment> ordered = OrgService.validateAndOrderDepartments(input);
        assertThat(ordered).extracting(RemoteDepartment::externalId).containsExactly("d_root", "d_child");
        assertThat(ordered.get(0).parentExternalId()).isNull();
        assertThat(ordered.get(0).name()).isEqualTo("d_root");
        assertThat(ordered.get(1).name()).hasSize(120);
    }

    @Test
    void validateAndOrderDepartments_rejectsEmptyIdDuplicateCycleAndMaxDepth() {
        assertThatThrownBy(
                        () ->
                                OrgService.validateAndOrderDepartments(
                                        List.of(new RemoteDepartment(" ", null, "A", 1, false))))
                .isInstanceOf(DomainException.class)
                .hasMessage("department_external_id_empty");

        assertThatThrownBy(
                        () ->
                                OrgService.validateAndOrderDepartments(
                                        List.of(
                                                new RemoteDepartment("d1", null, "A", 1, false),
                                                new RemoteDepartment("d1", null, "B", 2, false))))
                .isInstanceOf(DomainException.class)
                .hasMessage("duplicate_department_external_id");

        assertThatThrownBy(
                        () ->
                                OrgService.validateAndOrderDepartments(
                                        List.of(
                                                new RemoteDepartment("d1", "d2", "A", 1, false),
                                                new RemoteDepartment("d2", "d1", "B", 2, false))))
                .isInstanceOf(DomainException.class)
                .hasMessage("department_cycle_detected");

        List<RemoteDepartment> deep = new ArrayList<>();
        for (int i = 0; i <= OrgService.MAX_DEPARTMENT_DEPTH; i++) {
            deep.add(
                    new RemoteDepartment(
                            "d_" + i, i == 0 ? null : "d_" + (i - 1), "D" + i, i, false));
        }
        assertThatThrownBy(() -> OrgService.validateAndOrderDepartments(deep))
                .isInstanceOf(DomainException.class)
                .hasMessage("department_depth_exceeded");
    }

    @Test
    void syncFromFeishu_throwsWhenDisabled() throws Exception {
        OrgPostgresTestSupport.withIsolatedSchema(
                "org_svc_sync_off",
                NOW,
                false,
                ctx -> {
                    AuthContext actor =
                            OrgPostgresTestSupport.seedActiveSuperAdmin(
                                    ctx, "usr_super", "ses_super");
                    assertThatThrownBy(() -> ctx.orgService().syncFromFeishu(actor))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("feishu_not_enabled")
                            .extracting(e -> ((DomainException) e).getStatus())
                            .isEqualTo(HttpStatus.CONFLICT);
                });
    }

    @Test
    void syncFromFeishuSystem_circuitBreakersForEmptyDepartmentsAndEmptyEmployees()
            throws Exception {
        OrgPostgresTestSupport.withIsolatedSchema(
                "org_svc_sync_cb1",
                NOW,
                true,
                ctx -> {
                    OrgPostgresTestSupport.seedDepartment(
                            ctx,
                            "dept_real",
                            "ext_real",
                            null,
                            "真实部门",
                            "/dept_real/",
                            1,
                            DepartmentStatus.ACTIVE);
                    OrgPostgresTestSupport.expectFeishuTenantToken(ctx.feishuServer());
                    OrgPostgresTestSupport.expectFeishuDepartments(ctx.feishuServer(), "[]");
                    OrgPostgresTestSupport.expectFeishuDepartmentUsers(
                            ctx.feishuServer(), "0", "[]");

                    assertThatThrownBy(() -> ctx.orgService().syncFromFeishuSystem())
                            .isInstanceOf(DomainException.class)
                            .hasMessage("empty_remote_departments");
                    ctx.feishuServer().verify();
                });

        OrgPostgresTestSupport.withIsolatedSchema(
                "org_svc_sync_cb2",
                NOW,
                true,
                ctx -> {
                    OrgPostgresTestSupport.seedUser(
                            ctx,
                            "usr_fs",
                            "fs@corp.com",
                            "飞书用户",
                            UserRole.MEMBER,
                            UserStatus.ACTIVE,
                            AuthProvider.FEISHU,
                            null,
                            "u_fs",
                            "o_fs");
                    OrgPostgresTestSupport.expectFeishuTenantToken(ctx.feishuServer());
                    OrgPostgresTestSupport.expectFeishuDepartments(
                            ctx.feishuServer(),
                            "[{\"open_department_id\":\"ext_1\",\"parent_department_id\":\"0\",\"name\":\"研发\",\"order\":1}]");
                    OrgPostgresTestSupport.expectFeishuDepartmentUsers(
                            ctx.feishuServer(), "0", "[]");
                    OrgPostgresTestSupport.expectFeishuDepartmentUsers(
                            ctx.feishuServer(), "ext_1", "[]");

                    assertThatThrownBy(() -> ctx.orgService().syncFromFeishuSystem())
                            .isInstanceOf(DomainException.class)
                            .hasMessage("empty_remote_employees");
                    ctx.feishuServer().verify();
                });
    }

    @Test
    void syncFromFeishu_upsertsDepartmentsArchivesMissingMergesEmployeesAndDisablesDeparted()
            throws Exception {
        OrgPostgresTestSupport.withIsolatedSchema(
                "org_svc_sync_full",
                NOW,
                true,
                ctx -> {
                    AuthContext actor =
                            OrgPostgresTestSupport.seedActiveSuperAdmin(
                                    ctx, "usr_super", "ses_super");
                    // 存量：1 个待归档飞书部门、1 个应保留的 mock 部门、1 名离职飞书员工（含活跃会话）
                    OrgPostgresTestSupport.seedDepartment(
                            ctx,
                            "dept_old",
                            "ext_old",
                            null,
                            "旧部门",
                            "/dept_old/",
                            1,
                            DepartmentStatus.ACTIVE);
                    OrgPostgresTestSupport.seedDepartment(
                            ctx,
                            "dept_mock_root",
                            "mock_dept_root",
                            null,
                            "Mock总部",
                            "/dept_mock_root/",
                            1,
                            DepartmentStatus.ACTIVE);
                    OrgPostgresTestSupport.seedUser(
                            ctx,
                            "usr_departed",
                            "departed@corp.com",
                            "离职员工",
                            UserRole.MEMBER,
                            UserStatus.ACTIVE,
                            AuthProvider.FEISHU,
                            "F000",
                            "u_departed",
                            "o_departed");
                    OrgPostgresTestSupport.seedActiveSession(ctx, "ses_dep_1", "usr_departed");

                    OrgPostgresTestSupport.expectFeishuTenantToken(ctx.feishuServer());
                    OrgPostgresTestSupport.expectFeishuDepartments(
                            ctx.feishuServer(),
                            "["
                                    + "{\"open_department_id\":\"ext_root\",\"parent_department_id\":\"0\",\"name\":\"总部\",\"order\":1},"
                                    + "{\"open_department_id\":\"ext_rd\",\"parent_department_id\":\"ext_root\",\"name\":\"研发部\",\"order\":2}"
                                    + "]");
                    OrgPostgresTestSupport.expectFeishuDepartmentUsers(
                            ctx.feishuServer(), "0", "[]");
                    // 同一员工先在总部按 open_id 出现，再在研发部携带 union_id + open_id 出现，验证合并与多部门归属
                    OrgPostgresTestSupport.expectFeishuDepartmentUsers(
                            ctx.feishuServer(),
                            "ext_root",
                            "[{\"open_id\":\"o_alice\",\"name\":\"Alice\",\"enterprise_email\":\"alice@corp.com\",\"department_ids\":[\"ext_root\"]}]");
                    OrgPostgresTestSupport.expectFeishuDepartmentUsers(
                            ctx.feishuServer(),
                            "ext_rd",
                            "[{\"union_id\":\"u_alice\",\"open_id\":\"o_alice\",\"name\":\"Alice\",\"enterprise_email\":\"alice@corp.com\",\"employee_no\":\"F101\",\"department_ids\":[\"ext_rd\"]}]");

                    FeishuSyncResponse resp = ctx.orgService().syncFromFeishu(actor);
                    assertThat(resp.departmentsUpserted()).isEqualTo(2);
                    assertThat(resp.departmentsArchived()).isEqualTo(1);
                    assertThat(resp.usersUpserted()).isEqualTo(1);
                    assertThat(resp.usersDisabled()).isEqualTo(1);
                    assertThat(resp.sessionsRevoked()).isEqualTo(1);

                    DepartmentEntity oldDept = ctx.departmentMapper().selectById("dept_old");
                    assertThat(oldDept.getStatus()).isEqualTo(DepartmentStatus.ARCHIVED);
                    DepartmentEntity mockDept = ctx.departmentMapper().selectById("dept_mock_root");
                    assertThat(mockDept.getStatus()).isEqualTo(DepartmentStatus.ACTIVE);

                    UserEntity departed = ctx.userMapper().selectById("usr_departed");
                    assertThat(departed.getStatus()).isEqualTo(UserStatus.DISABLED);
                    assertThat(
                                    ctx.authSessionPort()
                                            .isSessionActive("usr_departed", "ses_dep_1", NOW))
                            .isFalse();

                    ctx.feishuServer().verify();
                });
    }

    @Test
    void syncFromFeishuSystem_rejectsDepartmentPathTooLong() throws Exception {
        OrgPostgresTestSupport.withIsolatedSchema(
                "org_svc_sync_path",
                NOW,
                true,
                ctx -> {
                    // 构造 60 层深度且每层预置 40 字符长 ID 的存量部门，使路径总长超过 2048 字符上限
                    StringBuilder deptsJson = new StringBuilder("[");
                    String prevId = null;
                    StringBuilder prevPath = new StringBuilder("/");
                    for (int i = 0; i < 60; i++) {
                        String id = String.format("dept_%02d_%s", i, "x".repeat(32));
                        String extId = "ext_" + i;
                        prevPath.append(id).append("/");
                        OrgPostgresTestSupport.seedDepartment(
                                ctx,
                                id,
                                extId,
                                prevId,
                                "D" + i,
                                "/init_" + i + "/",
                                i,
                                DepartmentStatus.ACTIVE);
                        if (i > 0) {
                            deptsJson.append(",");
                        }
                        deptsJson
                                .append("{\"open_department_id\":\"")
                                .append(extId)
                                .append("\",\"parent_department_id\":\"")
                                .append(i == 0 ? "0" : "ext_" + (i - 1))
                                .append("\",\"name\":\"D")
                                .append(i)
                                .append("\",\"order\":")
                                .append(i)
                                .append("}");
                        prevId = id;
                    }
                    deptsJson.append("]");

                    OrgPostgresTestSupport.expectFeishuTenantToken(ctx.feishuServer());
                    OrgPostgresTestSupport.expectFeishuDepartments(
                            ctx.feishuServer(), deptsJson.toString());
                    OrgPostgresTestSupport.expectFeishuDepartmentUsers(
                            ctx.feishuServer(), "0", "[]");
                    for (int i = 0; i < 60; i++) {
                        OrgPostgresTestSupport.expectFeishuDepartmentUsers(
                                ctx.feishuServer(), "ext_" + i, "[]");
                    }

                    assertThatThrownBy(() -> ctx.orgService().syncFromFeishuSystem())
                            .isInstanceOf(DomainException.class)
                            .hasMessage("department_path_too_long");
                });
    }

    @Test
    void syncFromFeishu_promotesChildDepartmentToRootAndClearsParentIdInPostgres()
            throws Exception {
        OrgPostgresTestSupport.withIsolatedSchema(
                "org_svc_sync_promote",
                NOW,
                true,
                ctx -> {
                    AuthContext actor =
                            OrgPostgresTestSupport.seedActiveSuperAdmin(
                                    ctx, "usr_super", "ses_super");
                    OrgPostgresTestSupport.seedDepartment(
                            ctx,
                            "dept_old",
                            "ext_old",
                            null,
                            "旧父部门",
                            "/dept_old/",
                            1,
                            DepartmentStatus.ACTIVE);
                    OrgPostgresTestSupport.seedDepartment(
                            ctx,
                            "dept_promoted",
                            "ext_promoted",
                            "dept_old",
                            "升级部门",
                            "/dept_old/dept_promoted/",
                            2,
                            DepartmentStatus.ACTIVE);

                    OrgPostgresTestSupport.expectFeishuTenantToken(ctx.feishuServer());
                    OrgPostgresTestSupport.expectFeishuDepartments(
                            ctx.feishuServer(),
                            "["
                                    + "{\"open_department_id\":\"ext_old\",\"parent_department_id\":\"0\",\"name\":\"旧父部门\",\"order\":1},"
                                    + "{\"open_department_id\":\"ext_promoted\",\"parent_department_id\":\"0\",\"name\":\"升级部门\",\"order\":2}"
                                    + "]");
                    OrgPostgresTestSupport.expectFeishuDepartmentUsers(
                            ctx.feishuServer(), "0", "[]");
                    OrgPostgresTestSupport.expectFeishuDepartmentUsers(
                            ctx.feishuServer(), "ext_old", "[]");
                    OrgPostgresTestSupport.expectFeishuDepartmentUsers(
                            ctx.feishuServer(), "ext_promoted", "[]");

                    FeishuSyncResponse resp = ctx.orgService().syncFromFeishu(actor);
                    assertThat(resp.departmentsUpserted()).isEqualTo(2);

                    DepartmentEntity persisted =
                            ctx.departmentMapper().selectById("dept_promoted");
                    assertThat(persisted).isNotNull();
                    assertThat(persisted.getParentId()).isNull();
                    assertThat(persisted.getPath()).isEqualTo("/dept_promoted/");
                    assertThat(persisted.getStatus()).isEqualTo(DepartmentStatus.ACTIVE);

                    DepartmentListResponse listResp =
                            ctx.orgService().listDepartments(actor, false);
                    assertThat(listResp.items())
                            .filteredOn(item -> "dept_promoted".equals(item.id()))
                            .singleElement()
                            .satisfies(
                                    item -> {
                                        assertThat(item.parentId()).isNull();
                                        assertThat(item.path()).isEqualTo("/dept_promoted/");
                                    });

                    ctx.feishuServer().verify();
                });
    }

    @Test
    void syncFromFeishu_deduplicatesMembershipsWhenSplitRecordsMatchSameExistingUser()
            throws Exception {
        OrgPostgresTestSupport.withIsolatedSchema(
                "org_svc_split_user",
                NOW,
                true,
                ctx -> {
                    AuthContext actor =
                            OrgPostgresTestSupport.seedActiveSuperAdmin(
                                    ctx, "usr_super", "ses_super");
                    OrgPostgresTestSupport.seedDepartment(
                            ctx,
                            "dept_a",
                            "ext_a",
                            null,
                            "部门A",
                            "/dept_a/",
                            1,
                            DepartmentStatus.ACTIVE);
                    OrgPostgresTestSupport.seedDepartment(
                            ctx,
                            "dept_b",
                            "ext_b",
                            null,
                            "部门B",
                            "/dept_b/",
                            2,
                            DepartmentStatus.ACTIVE);
                    OrgPostgresTestSupport.seedUser(
                            ctx,
                            "usr_existing",
                            "split@corp.com",
                            "SplitUser",
                            UserRole.MEMBER,
                            UserStatus.ACTIVE,
                            AuthProvider.FEISHU,
                            "F200",
                            "u_same",
                            "o_same");

                    OrgPostgresTestSupport.expectFeishuTenantToken(ctx.feishuServer());
                    OrgPostgresTestSupport.expectFeishuDepartments(
                            ctx.feishuServer(),
                            "["
                                    + "{\"open_department_id\":\"ext_a\",\"parent_department_id\":\"0\",\"name\":\"部门A\",\"order\":1},"
                                    + "{\"open_department_id\":\"ext_b\",\"parent_department_id\":\"0\",\"name\":\"部门B\",\"order\":2}"
                                    + "]");
                    OrgPostgresTestSupport.expectFeishuDepartmentUsers(
                            ctx.feishuServer(), "0", "[]");
                    // 两条远端记录分别只携带 union_id 与 open_id，mergeRemoteEmployees 不会合并，但在本地匹配到同一既有用户
                    OrgPostgresTestSupport.expectFeishuDepartmentUsers(
                            ctx.feishuServer(),
                            "ext_a",
                            "[{\"union_id\":\"u_same\",\"name\":\"SplitUser\",\"enterprise_email\":\"split@corp.com\",\"department_ids\":[\"ext_a\"]}]");
                    OrgPostgresTestSupport.expectFeishuDepartmentUsers(
                            ctx.feishuServer(),
                            "ext_b",
                            "[{\"open_id\":\"o_same\",\"name\":\"SplitUser\",\"enterprise_email\":\"split@corp.com\",\"department_ids\":[\"ext_a\",\"ext_b\"]}]");

                    FeishuSyncResponse resp = ctx.orgService().syncFromFeishu(actor);
                    assertThat(resp.departmentsUpserted()).isEqualTo(2);

                    List<Map<String, Object>> rows =
                            ctx.jdbc()
                                    .queryForList(
                                            "SELECT department_id, primary_department"
                                                    + " FROM user_departments WHERE user_id = ?"
                                                    + " ORDER BY primary_department DESC, department_id ASC",
                                            "usr_existing");
                    assertThat(rows).hasSize(2);
                    assertThat(rows.get(0).get("department_id")).isEqualTo("dept_a");
                    assertThat(rows.get(0).get("primary_department")).isEqualTo(true);
                    assertThat(rows.get(1).get("department_id")).isEqualTo("dept_b");
                    assertThat(rows.get(1).get("primary_department")).isEqualTo(false);

                    ctx.feishuServer().verify();
                });
    }

    @Test
    void syncFromFeishuAndDeptAdminScopes_persistAcrossMultipleBatches() throws Exception {
        OrgPostgresTestSupport.withIsolatedSchema(
                "org_svc_batch",
                NOW,
                true,
                ctx -> {
                    AuthContext actor =
                            OrgPostgresTestSupport.seedActiveSuperAdmin(
                                    ctx, "usr_super", "ses_super");
                    OrgPostgresTestSupport.seedDepartment(
                            ctx,
                            "dept_keep",
                            "ext_keep",
                            null,
                            "保留部门",
                            "/dept_keep/",
                            0,
                            DepartmentStatus.ACTIVE);

                    int batchCount = 205;
                    for (int i = 0; i < batchCount; i++) {
                        String suffix = String.format("%03d", i);
                        OrgPostgresTestSupport.seedDepartment(
                                ctx,
                                "dept_old_" + suffix,
                                "ext_old_" + suffix,
                                null,
                                "旧部门" + suffix,
                                "/dept_old_" + suffix + "/",
                                i + 1,
                                DepartmentStatus.ACTIVE);
                        OrgPostgresTestSupport.seedUser(
                                ctx,
                                "usr_old_" + suffix,
                                "old_" + suffix + "@corp.com",
                                "Old" + suffix,
                                UserRole.MEMBER,
                                UserStatus.ACTIVE,
                                AuthProvider.FEISHU,
                                "OLD" + suffix,
                                "u_old_" + suffix,
                                "o_old_" + suffix);
                        OrgPostgresTestSupport.seedActiveSession(
                                ctx, "ses_old_" + suffix, "usr_old_" + suffix);
                    }

                    StringBuilder activeUsersJson = new StringBuilder("[");
                    for (int i = 0; i < batchCount; i++) {
                        if (i > 0) {
                            activeUsersJson.append(",");
                        }
                        String suffix = String.format("%03d", i);
                        activeUsersJson
                                .append("{\"union_id\":\"u_new_")
                                .append(suffix)
                                .append("\",\"open_id\":\"o_new_")
                                .append(suffix)
                                .append("\",\"name\":\"New")
                                .append(suffix)
                                .append("\",\"enterprise_email\":\"new_")
                                .append(suffix)
                                .append("@corp.com\",\"employee_no\":\"NEW")
                                .append(suffix)
                                .append("\",\"department_ids\":[\"ext_keep\"]}");
                    }
                    activeUsersJson.append("]");

                    OrgPostgresTestSupport.expectFeishuTenantToken(ctx.feishuServer());
                    OrgPostgresTestSupport.expectFeishuDepartments(
                            ctx.feishuServer(),
                            "[{\"open_department_id\":\"ext_keep\",\"parent_department_id\":\"0\",\"name\":\"保留部门\",\"order\":0}]");
                    OrgPostgresTestSupport.expectFeishuDepartmentUsers(
                            ctx.feishuServer(), "0", "[]");
                    OrgPostgresTestSupport.expectFeishuDepartmentUsers(
                            ctx.feishuServer(), "ext_keep", activeUsersJson.toString());

                    FeishuSyncResponse resp = ctx.orgService().syncFromFeishu(actor);
                    assertThat(resp.departmentsUpserted()).isEqualTo(1);
                    assertThat(resp.departmentsArchived()).isEqualTo(batchCount);
                    assertThat(resp.usersUpserted()).isEqualTo(batchCount);
                    assertThat(resp.usersDisabled()).isEqualTo(batchCount);
                    assertThat(resp.sessionsRevoked()).isEqualTo(batchCount);

                    Integer archivedCount =
                            ctx.jdbc()
                                    .queryForObject(
                                            "SELECT COUNT(*) FROM departments"
                                                    + " WHERE id LIKE 'dept_old_%' AND status = 'archived'",
                                            Integer.class);
                    assertThat(archivedCount).isEqualTo(batchCount);

                    Integer disabledCount =
                            ctx.jdbc()
                                    .queryForObject(
                                            "SELECT COUNT(*) FROM users"
                                                    + " WHERE id LIKE 'usr_old_%' AND status = 'disabled'",
                                            Integer.class);
                    assertThat(disabledCount).isEqualTo(batchCount);

                    Integer revokedSessionCount =
                            ctx.jdbc()
                                    .queryForObject(
                                            "SELECT COUNT(*) FROM auth_sessions"
                                                    + " WHERE id LIKE 'ses_old_%' AND revoked_at IS NOT NULL",
                                            Integer.class);
                    assertThat(revokedSessionCount).isEqualTo(batchCount);

                    Integer membershipCount =
                            ctx.jdbc()
                                    .queryForObject(
                                            "SELECT COUNT(*) FROM user_departments WHERE department_id = 'dept_keep'",
                                            Integer.class);
                    assertThat(membershipCount).isEqualTo(batchCount);

                    // 验证跨批次授予部门管理员范围（> 200 条）
                    OrgPostgresTestSupport.seedUser(
                            ctx,
                            "usr_scope_admin",
                            "scope_admin@corp.com",
                            "ScopeAdmin",
                            UserRole.MEMBER,
                            UserStatus.ACTIVE,
                            AuthProvider.LOCAL,
                            "SA001",
                            null,
                            null);
                    List<ManagedDepartmentInput> scopeInputs = new ArrayList<>(batchCount);
                    for (int i = 0; i < batchCount; i++) {
                        String deptId = String.format("dept_scope_%03d", i);
                        OrgPostgresTestSupport.seedDepartment(
                                ctx,
                                deptId,
                                "ext_scope_" + i,
                                null,
                                "授权部门" + i,
                                "/" + deptId + "/",
                                i,
                                DepartmentStatus.ACTIVE);
                        scopeInputs.add(new ManagedDepartmentInput(deptId, i % 2 == 0));
                    }

                    OrgUserResponse updated =
                            ctx.orgService()
                                    .updateUserRole(
                                            actor,
                                            "usr_scope_admin",
                                            UserRole.DEPT_ADMIN,
                                            scopeInputs);
                    assertThat(updated.role()).isEqualTo(UserRole.DEPT_ADMIN);
                    assertThat(updated.managedDepartmentIds()).hasSize(batchCount);

                    Integer persistedScopes =
                            ctx.jdbc()
                                    .queryForObject(
                                            "SELECT COUNT(*) FROM dept_admin_scopes WHERE user_id = 'usr_scope_admin'",
                                            Integer.class);
                    assertThat(persistedScopes).isEqualTo(batchCount);

                    ctx.feishuServer().verify();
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

    @Test
    void syncFromFeishuSystem_parallelFetchIsBoundedAndPropagatesMdc() throws Exception {
        OrgPostgresTestSupport.withIsolatedSchema(
                "org_svc_parallel_fetch",
                ctx -> {
                    int departmentCount = 12;
                    List<RemoteDepartment> remoteDepartments = new ArrayList<>();
                    for (int i = 0; i < departmentCount; i++) {
                        remoteDepartments.add(
                                new RemoteDepartment("ext_" + i, "0", "部门" + i, i, false));
                    }
                    AtomicInteger active = new AtomicInteger();
                    AtomicInteger maxActive = new AtomicInteger();
                    Set<String> observedMdc = ConcurrentHashMap.newKeySet();
                    FeishuClient fakeClient =
                            new FeishuClient(
                                    TestProperties.feishu()
                                            .enabled(true)
                                            .appId("cli_fake")
                                            .appSecret("sec_fake")
                                            .redirectUri("http://localhost:8000/callback")
                                            .build(),
                                    ctx.clock()) {
                                @Override
                                public boolean isEnabled() {
                                    return true;
                                }

                                @Override
                                public List<RemoteDepartment> listDepartments() {
                                    return remoteDepartments;
                                }

                                @Override
                                public List<RemoteEmployee> listDepartmentUsers(
                                        String departmentExternalId) {
                                    int current = active.incrementAndGet();
                                    maxActive.accumulateAndGet(current, Math::max);
                                    observedMdc.add(String.valueOf(MDC.get("sync_trace_id")));
                                    try {
                                        Thread.sleep(40);
                                    } catch (InterruptedException e) {
                                        Thread.currentThread().interrupt();
                                        throw new DomainException(
                                                HttpStatus.BAD_GATEWAY, "feishu_upstream_error");
                                    } finally {
                                        active.decrementAndGet();
                                    }
                                    return List.of();
                                }
                            };
                    OrgService service =
                            new OrgService(
                                    ctx.userMapper(),
                                    ctx.departmentMapper(),
                                    ctx.userDepartmentMapper(),
                                    ctx.deptAdminScopeMapper(),
                                    ctx.authSessionPort(),
                                    fakeClient,
                                    ctx.transactionTemplate(),
                                    ctx.clock());
                    MDC.put("sync_trace_id", "trace-sync-1");
                    try {
                        FeishuSyncResponse response = service.syncFromFeishuSystem();
                        assertThat(response.departmentsUpserted()).isEqualTo(departmentCount);
                    } finally {
                        MDC.remove("sync_trace_id");
                        service.shutdownFeishuFetchExecutor();
                    }
                    assertThat(maxActive.get())
                            .isBetween(2, OrgService.FEISHU_FETCH_CONCURRENCY);
                    assertThat(observedMdc)
                            .isNotEmpty()
                            .containsOnly("trace-sync-1");
                    assertThat(ctx.departmentMapper().selectCount(null))
                            .isEqualTo((long) departmentCount);
                });
    }

    @Test
    void syncFromFeishuSystem_propagatesParallelDepartmentFetchFailureWithoutWrites()
            throws Exception {
        OrgPostgresTestSupport.withIsolatedSchema(
                "org_svc_parallel_fail",
                NOW,
                true,
                ctx -> {
                    OrgPostgresTestSupport.expectFeishuTenantToken(ctx.feishuServer());
                    OrgPostgresTestSupport.expectFeishuDepartments(
                            ctx.feishuServer(),
                            "["
                                    + "{\"open_department_id\":\"ext_ok\",\"parent_department_id\":\"0\",\"name\":\"正常部门\",\"order\":1},"
                                    + "{\"open_department_id\":\"ext_fail\",\"parent_department_id\":\"0\",\"name\":\"故障部门\",\"order\":2}"
                                    + "]");
                    OrgPostgresTestSupport.expectFeishuDepartmentUsers(
                            ctx.feishuServer(), "0", "[]");
                    OrgPostgresTestSupport.expectFeishuDepartmentUsers(
                            ctx.feishuServer(), "ext_ok", "[]");
                    ctx.feishuServer()
                            .expect(
                                    requestTo(
                                            OrgPostgresTestSupport.FEISHU_TEST_BASE_URL
                                                    + "/open-apis/contact/v3/users/find_by_department"
                                                    + "?department_id=ext_fail"
                                                    + "&department_id_type=open_department_id"
                                                    + "&user_id_type=open_id&page_size=50"))
                            .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR));

                    assertThatThrownBy(() -> ctx.orgService().syncFromFeishuSystem())
                            .isInstanceOf(DomainException.class)
                            .hasMessage("feishu_upstream_error")
                            .extracting(e -> ((DomainException) e).getStatus())
                            .isEqualTo(HttpStatus.BAD_GATEWAY);
                    assertThat(ctx.departmentMapper().selectCount(null)).isZero();
                });
    }
}
