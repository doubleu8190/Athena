package com.athena.org.service;



import com.athena.security.enums.AuthProvider;
import com.athena.org.enums.DepartmentStatus;
import com.athena.security.enums.UserStatus;
import com.athena.security.enums.AuthProvider;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.auth.entity.AuthSessionEntity;
import com.athena.auth.mapper.AuthSessionMapper;
import com.athena.auth.model.AuthModels.UserOrgMembership;
import com.athena.common.TestTransactionTemplates;
import com.athena.org.client.FeishuClient;
import com.athena.org.entity.DepartmentEntity;
import com.athena.org.entity.DeptAdminScopeEntity;
import com.athena.org.entity.UserDepartmentEntity;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.DepartmentMapper;
import com.athena.org.mapper.DeptAdminScopeMapper;
import com.athena.org.mapper.UserDepartmentMapper;
import com.athena.org.mapper.UserMapper;
import com.athena.org.model.OrgModels.DepartmentListResponse;
import com.athena.org.model.OrgModels.FeishuSyncResponse;
import com.athena.org.model.OrgModels.ManagedDepartmentInput;
import com.athena.org.model.OrgModels.OrgUserListResponse;
import com.athena.org.model.OrgModels.OrgUserResponse;
import com.athena.org.model.OrgModels.RemoteDepartment;
import com.athena.org.model.OrgModels.RemoteEmployee;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.security.enums.UserRole;
import com.athena.web.DomainException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;

class OrgServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    private UserMapper userMapper;
    private DepartmentMapper departmentMapper;
    private UserDepartmentMapper userDepartmentMapper;
    private DeptAdminScopeMapper deptAdminScopeMapper;
    private AuthSessionMapper authSessionMapper;
    private FeishuClient feishuClient;
    private OrgService orgService;
    private AuthContext superAdminActor;

    @BeforeEach
    void setUp() {
        userMapper = mock(UserMapper.class);
        departmentMapper = mock(DepartmentMapper.class);
        userDepartmentMapper = mock(UserDepartmentMapper.class);
        deptAdminScopeMapper = mock(DeptAdminScopeMapper.class);
        authSessionMapper = mock(AuthSessionMapper.class);
        feishuClient = mock(FeishuClient.class);

        orgService = new OrgService(
                userMapper,
                departmentMapper,
                userDepartmentMapper,
                deptAdminScopeMapper,
                authSessionMapper,
                feishuClient,
                TestTransactionTemplates.passthrough(),
                Clock.fixed(NOW, ZoneOffset.UTC));

        AuthUser adminUser = new AuthUser(
                "usr_admin",
                "admin@athena.local",
                "Admin",
                UserStatus.ACTIVE,
                UserRole.SUPER_ADMIN,
                AuthProvider.LOCAL,
                null,
                "CTO",
                NOW,
                NOW);
        superAdminActor = new AuthContext(adminUser, "sess_admin");
    }

    private void stubActiveSuperAdmin() {
        AuthSessionEntity session = new AuthSessionEntity();
        session.setId("sess_admin");
        session.setUserId("usr_admin");
        session.setExpiresAt(NOW.plusSeconds(3600));
        when(authSessionMapper.selectOne(any())).thenReturn(session);

        UserEntity adminEntity = userEntity("usr_admin", "admin@athena.local", "Admin", "active", "super_admin", "local");
        when(userMapper.selectOne(any())).thenReturn(adminEntity);
    }

    private static UserEntity userEntity(
            String id, String email, String name, String status, String role, String provider) {
        UserEntity u = new UserEntity();
        u.setId(id);
        u.setEmail(email);
        u.setDisplayName(name);
        u.setStatus(UserStatus.fromValue(status));
        u.setRole(UserRole.fromValue(role));
        u.setAuthProvider(AuthProvider.fromValue(provider));
        u.setEmployeeNo("E-" + id);
        u.setJobTitle("Engineer");
        u.setAvatarUrl("https://avatar.example/" + id);
        u.setLastSyncedAt(NOW);
        u.setCreatedAt(NOW);
        u.setUpdatedAt(NOW);
        return u;
    }

    private static DepartmentEntity deptEntity(
            String id, String extId, String parentId, String name, String path, Integer orderIndex, String status) {
        DepartmentEntity d = new DepartmentEntity();
        d.setId(id);
        d.setExternalId(extId);
        d.setParentId(parentId);
        d.setName(name);
        d.setPath(path);
        d.setSortOrder(orderIndex);
        d.setStatus(DepartmentStatus.fromValue(status));
        d.setLastSyncedAt(NOW);
        d.setCreatedAt(NOW);
        d.setUpdatedAt(NOW);
        return d;
    }

    private static UserDepartmentEntity membership(String userId, String deptId, boolean isPrimary) {
        UserDepartmentEntity m = new UserDepartmentEntity();
        m.setUserId(userId);
        m.setDepartmentId(deptId);
        m.setPrimaryDepartment(isPrimary);
        return m;
    }

    private static DeptAdminScopeEntity scope(String userId, String deptId, boolean includeSub) {
        DeptAdminScopeEntity s = new DeptAdminScopeEntity();
        s.setUserId(userId);
        s.setDepartmentId(deptId);
        s.setIncludeSubdepartments(includeSub);
        s.setGrantedBy("usr_admin");
        s.setCreatedAt(NOW);
        return s;
    }

    // ---- requireActiveSuperAdmin ----

    @Test
    void requireActiveSuperAdmin_rejectsNullActorOrMissingSessionOrNonSuperAdmin() {
        assertThatThrownBy(() -> orgService.listDepartments(null, false))
                .isInstanceOf(DomainException.class)
                .hasMessage("admin_required")
                .extracting(e -> ((DomainException) e).getStatus())
                .isEqualTo(HttpStatus.FORBIDDEN);

        assertThatThrownBy(() -> orgService.listDepartments(new AuthContext(null, "s1"), false))
                .isInstanceOf(DomainException.class)
                .hasMessage("admin_required");

        assertThatThrownBy(() -> orgService.listDepartments(new AuthContext(superAdminActor.user(), null), false))
                .isInstanceOf(DomainException.class)
                .hasMessage("admin_required");

        when(authSessionMapper.selectOne(any())).thenReturn(null);
        assertThatThrownBy(() -> orgService.listDepartments(superAdminActor, false))
                .isInstanceOf(DomainException.class)
                .hasMessage("admin_required");

        AuthSessionEntity session = new AuthSessionEntity();
        session.setId("sess_admin");
        when(authSessionMapper.selectOne(any())).thenReturn(session);
        when(userMapper.selectOne(any())).thenReturn(null);
        assertThatThrownBy(() -> orgService.listDepartments(superAdminActor, false))
                .isInstanceOf(DomainException.class)
                .hasMessage("admin_required");

        UserEntity member = userEntity("usr_admin", "a@b.com", "M", "active", "member", "local");
        when(userMapper.selectOne(any())).thenReturn(member);
        assertThatThrownBy(() -> orgService.listDepartments(superAdminActor, false))
                .isInstanceOf(DomainException.class)
                .hasMessage("admin_required");
    }

    // ---- listDepartments ----

    @Test
    void listDepartments_returnsActiveUserCountsAndHandlesNullOrderIndex() {
        stubActiveSuperAdmin();
        DepartmentEntity d1 = deptEntity("dept_1", "ext_1", null, "Root", "/dept_1/", null, "active");
        DepartmentEntity d2 = deptEntity("dept_2", "ext_2", "dept_1", "Arch", "/dept_1/dept_2/", 5, "archived");
        when(departmentMapper.selectList(any())).thenReturn(List.of(d1, d2));

        UserEntity u1 = userEntity("u1", "u1@a.com", "U1", "active", "member", "local");
        UserEntity u2 = userEntity("u2", "u2@a.com", "U2", "active", "member", "local");
        when(userMapper.selectList(any())).thenReturn(List.of(u1, u2));
        when(userDepartmentMapper.selectList(null))
                .thenReturn(List.of(membership("u1", "dept_1", true), membership("u2", "dept_1", true), membership("u_inactive", "dept_2", true)));

        DepartmentListResponse resp = orgService.listDepartments(superAdminActor, true);
        assertThat(resp.items()).hasSize(2);
        assertThat(resp.items().get(0).sortOrder()).isZero();
        assertThat(resp.items().get(0).userCount()).isEqualTo(2L);
        assertThat(resp.items().get(1).userCount()).isEqualTo(0L);
    }

    @Test
    void listDepartments_whenNoActiveUsers_returnsZeroCounts() {
        stubActiveSuperAdmin();
        DepartmentEntity d1 = deptEntity("dept_1", "ext_1", null, "Root", "/dept_1/", 1, "active");
        when(departmentMapper.selectList(any())).thenReturn(List.of(d1));
        when(userMapper.selectList(any())).thenReturn(List.of());

        DepartmentListResponse resp = orgService.listDepartments(superAdminActor, false);
        assertThat(resp.items()).hasSize(1);
        assertThat(resp.items().get(0).userCount()).isZero();
    }

    // ---- listUsers ----

    @Test
    void listUsers_returnsEmptyWhenDepartmentNotFoundOrNoMatchedDeptsOrNoMemberships() {
        stubActiveSuperAdmin();
        when(departmentMapper.selectById("dept_missing")).thenReturn(null);
        OrgUserListResponse r1 = orgService.listUsers(superAdminActor, "dept_missing", true, null, null, null, 1, 20);
        assertThat(r1.items()).isEmpty();
        assertThat(r1.total()).isZero();

        DepartmentEntity d1 = deptEntity("dept_1", "ext_1", null, "Root", "/dept_1/", 1, "active");
        when(departmentMapper.selectById("dept_1")).thenReturn(d1);
        when(departmentMapper.selectList(any())).thenReturn(List.of());
        OrgUserListResponse r2 = orgService.listUsers(superAdminActor, "dept_1", true, null, null, null, 1, 20);
        assertThat(r2.items()).isEmpty();

        when(departmentMapper.selectList(any())).thenReturn(List.of(d1));
        when(userDepartmentMapper.selectList(any())).thenReturn(List.of());
        OrgUserListResponse r3 = orgService.listUsers(superAdminActor, "dept_1", true, null, null, null, 1, 20);
        assertThat(r3.items()).isEmpty();
    }

    @Test
    void listUsers_supportsAllFiltersAndLoadsOrgRelations() {
        stubActiveSuperAdmin();
        DepartmentEntity d1 = deptEntity("dept_1", "ext_1", null, "Root", "/dept_1/", 1, "archived");
        when(departmentMapper.selectById("dept_1")).thenReturn(d1);
        when(departmentMapper.selectList(any())).thenReturn(List.of(d1));
        when(userDepartmentMapper.selectList(any())).thenReturn(List.of(membership("u1", "dept_1", true)));
        when(userMapper.selectCount(any())).thenReturn(1L);

        UserEntity u1 = userEntity("u1", "u1@a.com", "Alice", "active", "dept_admin", "feishu");
        when(userMapper.selectList(any())).thenReturn(List.of(u1));
        when(deptAdminScopeMapper.selectList(any())).thenReturn(List.of(scope("u1", "dept_1", true)));

        OrgUserListResponse resp = orgService.listUsers(
                superAdminActor, " dept_1 ", true, "dept_admin", "active", "Alice", 1, 10);
        assertThat(resp.total()).isEqualTo(1L);
        assertThat(resp.items()).hasSize(1);
        OrgUserResponse item = resp.items().get(0);
        assertThat(item.id()).isEqualTo("u1");
        assertThat(item.departments()).hasSize(1);
        assertThat(item.managedDepartments()).hasSize(1);
        assertThat(item.managedDepartmentIds()).containsExactly("dept_1");
    }

    @Test
    void listUsers_withoutSubdepartmentsAndZeroTotalAndInvalidFilters() {
        stubActiveSuperAdmin();
        DepartmentEntity d1 = deptEntity("dept_1", "ext_1", null, "Root", "/dept_1/", 1, "active");
        when(departmentMapper.selectById("dept_1")).thenReturn(d1);
        when(userDepartmentMapper.selectList(any())).thenReturn(List.of(membership("u1", "dept_1", true)));
        when(userMapper.selectCount(any())).thenReturn(0L);

        OrgUserListResponse r = orgService.listUsers(superAdminActor, "dept_1", false, null, null, "  ", 1, 10);
        assertThat(r.items()).isEmpty();

        assertThatThrownBy(() -> orgService.listUsers(superAdminActor, null, false, "bad_role", null, null, 1, 10))
                .isInstanceOf(DomainException.class)
                .hasMessage("user_role_invalid");

        assertThatThrownBy(() -> orgService.listUsers(superAdminActor, null, false, null, "bad_status", null, 1, 10))
                .isInstanceOf(DomainException.class)
                .hasMessage("user_status_invalid");
    }

    // ---- updateUserRole ----

    @Test
    void updateUserRole_validatesRoleScopesDepartmentAndUserExistence() {
        stubActiveSuperAdmin();
        assertThatThrownBy(() -> orgService.updateUserRole(superAdminActor, "u1", null, null))
                .isInstanceOf(DomainException.class)
                .hasMessage("user_role_invalid");

        assertThatThrownBy(() -> orgService.updateUserRole(superAdminActor, "u1", UserRole.DEPT_ADMIN, List.of()))
                .isInstanceOf(DomainException.class)
                .hasMessage("dept_admin_departments_required");

        assertThatThrownBy(() -> orgService.updateUserRole(
                        superAdminActor, "u1", UserRole.DEPT_ADMIN, List.of(new ManagedDepartmentInput("  ", true))))
                .isInstanceOf(DomainException.class)
                .hasMessage("dept_admin_departments_required");

        assertThatThrownBy(() -> orgService.updateUserRole(
                        superAdminActor,
                        "u1",
                        UserRole.DEPT_ADMIN,
                        List.of(new ManagedDepartmentInput("d1", true), new ManagedDepartmentInput("d1", false))))
                .isInstanceOf(DomainException.class)
                .hasMessage("duplicate_department_scope");

        when(departmentMapper.selectList(any())).thenReturn(List.of());
        assertThatThrownBy(() -> orgService.updateUserRole(
                        superAdminActor, "u1", UserRole.DEPT_ADMIN, List.of(new ManagedDepartmentInput("d1", true))))
                .isInstanceOf(DomainException.class)
                .hasMessage("department_not_found");

        when(userMapper.selectByIdForUpdate("u_missing")).thenReturn(null);
        assertThatThrownBy(() -> orgService.updateUserRole(superAdminActor, "u_missing", UserRole.MEMBER, null))
                .isInstanceOf(DomainException.class)
                .hasMessage("user_not_found");
    }

    @Test
    void updateUserRole_protectsLastActiveSuperAdmin() {
        stubActiveSuperAdmin();
        UserEntity target = userEntity("usr_admin", "a@b.com", "Admin", "active", "super_admin", "local");
        when(userMapper.selectByIdForUpdate("usr_admin")).thenReturn(target);
        when(userMapper.countActiveSuperAdminsForUpdate()).thenReturn(1L);

        assertThatThrownBy(() -> orgService.updateUserRole(superAdminActor, "usr_admin", UserRole.MEMBER, null))
                .isInstanceOf(DomainException.class)
                .hasMessage("last_super_admin_protected")
                .extracting(e -> ((DomainException) e).getStatus())
                .isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void updateUserRole_succeedsForDeptAdminAndDemotesSuperAdminWhenAnotherExists() {
        stubActiveSuperAdmin();
        DepartmentEntity d1 = deptEntity("d1", "ext_1", null, "RD", "/d1/", 1, "active");
        when(departmentMapper.selectList(any())).thenReturn(List.of(d1));

        UserEntity target = userEntity("u2", "u2@a.com", "Admin2", "active", "super_admin", "local");
        when(userMapper.selectByIdForUpdate("u2")).thenReturn(target);
        when(userMapper.countActiveSuperAdminsForUpdate()).thenReturn(2L);
        when(userDepartmentMapper.selectList(any())).thenReturn(List.of());
        when(deptAdminScopeMapper.selectList(any())).thenReturn(List.of(scope("u2", "d1", true)));

        OrgUserResponse resp = orgService.updateUserRole(
                superAdminActor, "u2", UserRole.DEPT_ADMIN, List.of(new ManagedDepartmentInput(" d1 ", true)));

        assertThat(resp.role()).isEqualTo(UserRole.DEPT_ADMIN);
        assertThat(resp.managedDepartmentIds()).containsExactly("d1");
        verify(userMapper).updateById(target);
        verify(deptAdminScopeMapper).delete(any());
        verify(deptAdminScopeMapper).insert(any(DeptAdminScopeEntity.class));
    }

    // ---- updateUserStatus ----

    @Test
    void updateUserStatus_validatesAndProtectsLastSuperAdminAndRevokesSessionsOnDisable() {
        stubActiveSuperAdmin();
        assertThatThrownBy(() -> orgService.updateUserStatus(superAdminActor, "u1", null))
                .isInstanceOf(DomainException.class)
                .hasMessage("user_status_invalid");

        when(userMapper.selectByIdForUpdate("u_missing")).thenReturn(null);
        assertThatThrownBy(() -> orgService.updateUserStatus(superAdminActor, "u_missing", UserStatus.DISABLED))
                .isInstanceOf(DomainException.class)
                .hasMessage("user_not_found");

        UserEntity soleAdmin = userEntity("usr_admin", "a@b.com", "Admin", "active", "super_admin", "local");
        when(userMapper.selectByIdForUpdate("usr_admin")).thenReturn(soleAdmin);
        when(userMapper.countActiveSuperAdminsForUpdate()).thenReturn(1L);
        assertThatThrownBy(() -> orgService.updateUserStatus(superAdminActor, "usr_admin", UserStatus.DISABLED))
                .isInstanceOf(DomainException.class)
                .hasMessage("last_super_admin_protected");

        UserEntity member = userEntity("u1", "u1@a.com", "M1", "active", "member", "local");
        when(userMapper.selectByIdForUpdate("u1")).thenReturn(member);
        when(departmentMapper.selectList(any())).thenReturn(List.of());
        when(userDepartmentMapper.selectList(any())).thenReturn(List.of());
        when(deptAdminScopeMapper.selectList(any())).thenReturn(List.of());

        OrgUserResponse disabledResp = orgService.updateUserStatus(superAdminActor, "u1", UserStatus.DISABLED);
        assertThat(disabledResp.status()).isEqualTo(UserStatus.DISABLED);
        verify(authSessionMapper).revokeAllByUserId("u1", NOW);

        OrgUserResponse activeResp = orgService.updateUserStatus(superAdminActor, "u1", UserStatus.ACTIVE);
        assertThat(activeResp.status()).isEqualTo(UserStatus.ACTIVE);
        verify(authSessionMapper, times(1)).revokeAllByUserId("u1", NOW);
    }

    // ---- getUserOrgMembership & listActiveMockUsers ----

    @Test
    void getUserOrgMembership_andListActiveMockUsers() {
        DepartmentEntity d1 = deptEntity("d1", "ext_1", null, "RD", "/d1/", 1, "active");
        when(departmentMapper.selectList(any())).thenReturn(List.of(d1));
        when(userDepartmentMapper.selectList(any())).thenReturn(List.of(membership("u1", "d1", true), membership("u1", "d_missing", false)));
        when(deptAdminScopeMapper.selectList(any())).thenReturn(List.of(scope("u1", "d1", false), scope("u1", "d_missing", true)));

        UserOrgMembership mem = orgService.getUserOrgMembership("u1");
        assertThat(mem.departments()).hasSize(1);
        assertThat(mem.departments().get(0).primaryDepartment()).isTrue();
        assertThat(mem.managedDepartmentIds()).containsExactly("d1");

        UserEntity mockUser = userEntity("mock_1", "m@mock.local", "Mock", "active", "member", "mock");
        when(userMapper.selectList(any())).thenReturn(List.of(mockUser));
        List<OrgUserResponse> mocks = orgService.listActiveMockUsers();
        assertThat(mocks).hasSize(1);
        assertThat(mocks.get(0).id()).isEqualTo("mock_1");

        when(userMapper.selectList(any())).thenReturn(List.of());
        assertThat(orgService.listActiveMockUsers()).isEmpty();
    }

    // ---- validateAndOrderDepartments ----

    @Test
    void validateAndOrderDepartments_ordersParentsBeforeChildrenAndTruncatesLongNames() {
        String longName = "A".repeat(150);
        List<RemoteDepartment> input = List.of(
                new RemoteDepartment("child", "root", "Child", 2, false),
                new RemoteDepartment("root", "0", longName, 1, false),
                new RemoteDepartment("deleted_dept", "0", "Del", 0, true),
                new RemoteDepartment("blank_name", "unknown_parent", "   ", 1, false));

        List<RemoteDepartment> ordered = OrgService.validateAndOrderDepartments(input);
        assertThat(ordered).hasSize(3);
        assertThat(ordered.get(0).externalId()).isEqualTo("blank_name");
        assertThat(ordered.get(0).name()).isEqualTo("blank_name");
        assertThat(ordered.get(1).externalId()).isEqualTo("root");
        assertThat(ordered.get(1).parentExternalId()).isNull();
        assertThat(ordered.get(1).name()).hasSize(120);
        assertThat(ordered.get(2).externalId()).isEqualTo("child");
    }

    @Test
    void validateAndOrderDepartments_rejectsEmptyIdDuplicateCycleAndMaxDepth() {
        assertThatThrownBy(() -> OrgService.validateAndOrderDepartments(
                        List.of(new RemoteDepartment("  ", null, "X", 0, false))))
                .isInstanceOf(DomainException.class)
                .hasMessage("department_external_id_empty");

        assertThatThrownBy(() -> OrgService.validateAndOrderDepartments(List.of(
                        new RemoteDepartment("d1", null, "A", 0, false),
                        new RemoteDepartment("d1", null, "B", 1, false))))
                .isInstanceOf(DomainException.class)
                .hasMessage("duplicate_department_external_id");

        assertThatThrownBy(() -> OrgService.validateAndOrderDepartments(List.of(
                        new RemoteDepartment("a", "b", "A", 0, false),
                        new RemoteDepartment("b", "a", "B", 0, false))))
                .isInstanceOf(DomainException.class)
                .hasMessage("department_cycle_detected");

        List<RemoteDepartment> deepChain = new ArrayList<>();
        for (int i = 1; i <= OrgService.MAX_DEPARTMENT_DEPTH + 1; i++) {
            deepChain.add(new RemoteDepartment("d" + i, i == 1 ? null : "d" + (i - 1), "Dept " + i, i, false));
        }
        assertThatThrownBy(() -> OrgService.validateAndOrderDepartments(deepChain))
                .isInstanceOf(DomainException.class)
                .hasMessage("department_depth_exceeded");
    }

    // ---- syncFromFeishu / syncFromFeishuSystem ----

    @Test
    void syncFromFeishu_throwsWhenDisabled() {
        stubActiveSuperAdmin();
        when(feishuClient.isEnabled()).thenReturn(false);

        assertThatThrownBy(() -> orgService.syncFromFeishu(superAdminActor))
                .isInstanceOf(DomainException.class)
                .hasMessage("feishu_not_enabled")
                .extracting(e -> ((DomainException) e).getStatus())
                .isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    void syncFromFeishuSystem_circuitBreakersForEmptyDepartmentsAndEmptyEmployees() {
        when(feishuClient.isEnabled()).thenReturn(true);
        when(feishuClient.listDepartments()).thenReturn(List.of());
        when(feishuClient.listDepartmentUsers("0")).thenReturn(List.of());

        DepartmentEntity existingRealDept = deptEntity("d1", "od_real", null, "Real", "/d1/", 1, "active");
        when(departmentMapper.selectList(null)).thenReturn(List.of(existingRealDept));
        when(userMapper.selectList(any())).thenReturn(List.of());

        assertThatThrownBy(() -> orgService.syncFromFeishuSystem())
                .isInstanceOf(DomainException.class)
                .hasMessage("empty_remote_departments");

        DepartmentEntity mockDept = deptEntity("d_mock", "mock_dept_root", null, "Mock", "/d_mock/", 1, "active");
        UserEntity activeFeishuUser = userEntity("u_f", "f@a.com", "F", "active", "member", "feishu");
        when(departmentMapper.selectList(null)).thenReturn(List.of(mockDept));
        when(userMapper.selectList(any())).thenReturn(List.of(activeFeishuUser));

        assertThatThrownBy(() -> orgService.syncFromFeishuSystem())
                .isInstanceOf(DomainException.class)
                .hasMessage("empty_remote_employees");
    }

    @Test
    void syncFromFeishu_upsertsDepartmentsArchivesMissingMergesEmployeesAndDisablesDeparted() {
        stubActiveSuperAdmin();
        when(feishuClient.isEnabled()).thenReturn(true);

        RemoteDepartment rootDept = new RemoteDepartment("od_root", "0", "HQ", 1, false);
        RemoteDepartment childDept = new RemoteDepartment("od_rd", "od_root", "RD", 2, false);
        when(feishuClient.listDepartments()).thenReturn(List.of(childDept, rootDept));

        // Employee 1 appears first with only openId, then with unionId+openId -> should merge!
        RemoteEmployee emp1OpenOnly = new RemoteEmployee(
                null, "ou_1", null, "  ALICE@Example.COM ", null, null, null, List.of("od_root"), true);
        RemoteEmployee emp1WithUnion = new RemoteEmployee(
                "on_1", "ou_1", "Alice", "alice@example.com", "E001", "https://img/1", "Dev", List.of("od_rd", "od_unknown"), true);
        // Employee 2 has neither unionId nor openId -> skipped
        RemoteEmployee empNoId = new RemoteEmployee(null, null, "Ghost", null, null, null, null, List.of(), true);
        // Employee 3 is matched to an existing local user -> skipped (non-feishu provider)
        RemoteEmployee empLocalCollision = new RemoteEmployee(
                "on_local", "ou_local", "Local", "local@example.com", "E9", null, null, List.of("od_root"), true);
        // Employee 4 is inactive in Feishu -> disabled + sessions revoked
        RemoteEmployee empInactive = new RemoteEmployee(
                "on_inactive", "ou_inactive", "Bob", "invalid-email", "E002", null, null, List.of("od_root"), false);
        // Employee 5 has email owned by another user -> email not overwritten
        RemoteEmployee empEmailConflict = new RemoteEmployee(
                "on_new", "ou_new", "Charlie", "other@example.com", "E003", null, null, null, true);

        when(feishuClient.listDepartmentUsers("0")).thenReturn(List.of(emp1OpenOnly, empNoId));
        when(feishuClient.listDepartmentUsers("od_root")).thenReturn(List.of(emp1WithUnion, empLocalCollision, empInactive));
        when(feishuClient.listDepartmentUsers("od_rd")).thenReturn(List.of(empEmailConflict));

        DepartmentEntity existingRoot = deptEntity("dept_existing", "od_root", null, "Old HQ", "/dept_existing/", 1, "active");
        DepartmentEntity missingOldDept = deptEntity("dept_old", "od_old", null, "Old", "/dept_old/", 9, "active");
        DepartmentEntity mockDept = deptEntity("dept_mock", "mock_dept_root", null, "Mock", "/dept_mock/", 1, "active");
        when(departmentMapper.selectList(null)).thenReturn(List.of(existingRoot, missingOldDept, mockDept));

        UserEntity existingFeishuActive = userEntity("u_alice", "old@example.com", "Alice Old", "active", "member", "feishu");
        existingFeishuActive.setExternalUnionId("on_1");
        existingFeishuActive.setExternalOpenId("ou_1");

        UserEntity existingDeparted = userEntity("u_gone", "other@example.com", "Gone", "active", "member", "feishu");
        existingDeparted.setExternalUnionId("on_gone");

        UserEntity existingInactive = userEntity("u_bob", "bob@example.com", "Bob", "active", "member", "feishu");
        existingInactive.setExternalOpenId("ou_inactive");

        UserEntity existingLocal = userEntity("u_local", "local@example.com", "Local", "active", "super_admin", "local");
        existingLocal.setExternalUnionId("on_local");

        when(userMapper.selectList(any())).thenReturn(List.of(existingFeishuActive, existingDeparted, existingInactive, existingLocal));
        when(authSessionMapper.revokeAllByUserId(eq("u_gone"), eq(NOW))).thenReturn(2);
        when(authSessionMapper.revokeAllByUserId(eq("u_bob"), eq(NOW))).thenReturn(1);

        FeishuSyncResponse resp = orgService.syncFromFeishu(superAdminActor);

        assertThat(resp.departmentsUpserted()).isEqualTo(2);
        assertThat(resp.departmentsArchived()).isEqualTo(1);
        assertThat(resp.usersUpserted()).isEqualTo(2); // Alice (updated) + Charlie (inserted)
        assertThat(resp.usersDisabled()).isEqualTo(2); // Gone + Bob
        assertThat(resp.sessionsRevoked()).isEqualTo(3);
        assertThat(resp.syncedAt()).isEqualTo(NOW);

        assertThat(missingOldDept.getStatus()).isEqualTo(DepartmentStatus.ARCHIVED);
        assertThat(mockDept.getStatus()).isEqualTo(DepartmentStatus.ACTIVE);
        assertThat(existingFeishuActive.getEmail()).isEqualTo("alice@example.com");
        assertThat(existingDeparted.getStatus()).isEqualTo(UserStatus.DISABLED);
        assertThat(existingInactive.getStatus()).isEqualTo(UserStatus.DISABLED);

        ArgumentCaptor<UserEntity> insertedUserCaptor = ArgumentCaptor.forClass(UserEntity.class);
        verify(userMapper).insert(insertedUserCaptor.capture());
        assertThat(insertedUserCaptor.getValue().getDisplayName()).isEqualTo("Charlie");
        assertThat(insertedUserCaptor.getValue().getEmail()).isNull(); // conflict with u_gone's email
    }

    @Test
    void syncFromFeishuSystem_rejectsDepartmentPathTooLong() {
        when(feishuClient.isEnabled()).thenReturn(true);
        // Existing dept with huge id so child path exceeds 2048 chars
        String hugeId = "dept_" + "x".repeat(2045);
        DepartmentEntity existingParent = deptEntity(hugeId, "od_1", null, "P", "/" + hugeId + "/", 1, "active");
        when(feishuClient.listDepartments()).thenReturn(List.of(
                new RemoteDepartment("od_1", null, "P", 1, false),
                new RemoteDepartment("od_2", "od_1", "C", 2, false)));
        when(feishuClient.listDepartmentUsers(any())).thenReturn(List.of());
        when(departmentMapper.selectList(null)).thenReturn(List.of(existingParent));
        when(userMapper.selectList(any())).thenReturn(List.of());

        assertThatThrownBy(() -> orgService.syncFromFeishuSystem())
                .isInstanceOf(DomainException.class)
                .hasMessage("department_path_too_long");
        verify(departmentMapper, never()).insert(any(DepartmentEntity.class));
    }
}
