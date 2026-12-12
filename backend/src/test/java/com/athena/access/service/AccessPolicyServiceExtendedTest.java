package com.athena.access.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.access.entity.ResourceVisibilityGrantEntity;
import com.athena.access.mapper.ResourceVisibilityGrantMapper;
import com.athena.access.model.AccessModels.ResolvedVisibilityConfig;
import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.model.AccessModels.UserAccessSnapshot;
import com.athena.access.model.AccessModels.VisibilityGrant;
import com.athena.access.model.AccessModels.VisibilityGrantInput;
import com.athena.access.enums.GrantTargetType;
import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.org.entity.DepartmentEntity;
import com.athena.org.entity.DeptAdminScopeEntity;
import com.athena.org.entity.UserDepartmentEntity;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.DepartmentMapper;
import com.athena.org.mapper.DeptAdminScopeMapper;
import com.athena.org.mapper.UserDepartmentMapper;
import com.athena.org.mapper.UserMapper;
import com.athena.org.enums.DepartmentStatus;
import com.athena.org.enums.UserStatus;
import com.athena.security.enums.UserRole;
import com.athena.web.DomainException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class AccessPolicyServiceExtendedTest {

    private UserMapper userMapper;
    private DepartmentMapper departmentMapper;
    private UserDepartmentMapper userDepartmentMapper;
    private DeptAdminScopeMapper deptAdminScopeMapper;
    private ResourceVisibilityGrantMapper grantMapper;
    private AccessPolicyService service;

    @BeforeEach
    void setUp() {
        userMapper = mock(UserMapper.class);
        departmentMapper = mock(DepartmentMapper.class);
        userDepartmentMapper = mock(UserDepartmentMapper.class);
        deptAdminScopeMapper = mock(DeptAdminScopeMapper.class);
        grantMapper = mock(ResourceVisibilityGrantMapper.class);
        service = new AccessPolicyService(
                userMapper, departmentMapper, userDepartmentMapper, deptAdminScopeMapper, grantMapper);
    }

    private static UserEntity user(String id, String role, String status) {
        UserEntity u = new UserEntity();
        u.setId(id);
        u.setRole(UserRole.fromValue(role));
        u.setStatus(UserStatus.fromValue(status));
        return u;
    }

    private static DepartmentEntity dept(String id, String path, String status) {
        DepartmentEntity d = new DepartmentEntity();
        d.setId(id);
        d.setPath(path);
        d.setStatus(DepartmentStatus.fromValue(status));
        return d;
    }

    @Test
    void getUserSnapshot_handlesNullInactiveDeptAdminSubtreeAndAncestors() {
        assertThat(service.getUserSnapshot(null)).isNull();
        assertThat(service.getUserSnapshot("  ")).isNull();

        when(userMapper.selectOne(any())).thenReturn(null);
        assertThat(service.getUserSnapshot("u_missing")).isNull();

        when(userMapper.selectOne(any())).thenReturn(user("u_dis", "member", "disabled"));
        UserAccessSnapshot disSnap = service.getUserSnapshot("u_dis");
        assertThat(disSnap.isActive()).isFalse();

        // Dept admin with subtree scope + ancestor departments
        when(userMapper.selectOne(any())).thenReturn(user("u_da", "dept_admin", "active"));
        UserDepartmentEntity ud = new UserDepartmentEntity();
        ud.setUserId("u_da");
        ud.setDepartmentId("d_child");
        when(userDepartmentMapper.selectList(any())).thenReturn(List.of(ud));

        DepartmentEntity dRoot = dept("d_root", "/d_root/", "active");
        DepartmentEntity dChild = dept("d_child", "/d_root/d_child/", "active");
        DepartmentEntity dGrand = dept("d_grand", "/d_root/d_child/d_grand/", "active");

        DeptAdminScopeEntity scope = new DeptAdminScopeEntity();
        scope.setUserId("u_da");
        scope.setDepartmentId("d_child");
        scope.setIncludeSubdepartments(true);
        when(deptAdminScopeMapper.selectList(any())).thenReturn(List.of(scope));

        when(departmentMapper.selectList(any()))
                .thenReturn(List.of(dChild)) // member depts
                .thenReturn(List.of(dRoot)) // extra ancestors
                .thenReturn(List.of(dChild)) // scoped depts
                .thenReturn(List.of(dRoot, dChild, dGrand)); // all active for subtree expansion

        UserAccessSnapshot snap = service.getUserSnapshot("u_da");
        assertThat(snap.directDepartmentIds()).containsExactly("d_child");
        assertThat(snap.ancestorDepartmentIds()).containsExactlyInAnyOrder("d_child", "d_root");
        assertThat(snap.managedDepartmentIds()).containsExactlyInAnyOrder("d_child", "d_grand");
        assertThat(snap.subtreeManagedDepartmentIds()).containsExactlyInAnyOrder("d_child", "d_grand");
    }

    @Test
    void canReadFilterRequireAndManage_enforceBoundaries() {
        when(userMapper.selectOne(any())).thenReturn(user("u_mem", "member", "active"));
        when(userDepartmentMapper.selectList(any())).thenReturn(List.of());

        ResourceAccessTarget companyTarget =
                new ResourceAccessTarget(ResourceType.SKILL, "sk_1", VisibilityScope.COMPANY, null, null);
        ResourceAccessTarget deptTarget =
                new ResourceAccessTarget(ResourceType.SKILL, "sk_2", VisibilityScope.DEPARTMENT, null, "d_1");

        assertThat(service.canReadTarget("u_mem", companyTarget)).isTrue();
        assertThat(service.canManageResource("u_mem", null)).isFalse();
        assertThat(service.canManageResource("u_mem", companyTarget)).isFalse();
        assertThat(service.canCreateResource("u_mem", ResourceType.KNOWLEDGE_BASE, VisibilityScope.PERSONAL, null)).isTrue();

        // Readable but not manageable -> 403 permission_denied
        assertThatThrownBy(() -> service.requireManageable("u_mem", companyTarget, "skill_not_found"))
                .isInstanceOf(DomainException.class)
                .hasMessage("permission_denied")
                .extracting(e -> ((DomainException) e).getStatus())
                .isEqualTo(HttpStatus.FORBIDDEN);

        // Not readable -> 404 notFoundCode
        when(grantMapper.selectList(any())).thenReturn(List.of());
        assertThatThrownBy(() -> service.requireReadableOrNotFound("u_mem", deptTarget, "skill_not_found"))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_not_found")
                .extracting(e -> ((DomainException) e).getStatus())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThatThrownBy(() -> service.requireManageable("u_mem", deptTarget, "skill_not_found"))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_not_found");

        // filterReadableTargets with role grant
        ResourceVisibilityGrantEntity roleGrant = new ResourceVisibilityGrantEntity();
        roleGrant.setId("rvg_1");
        roleGrant.setResourceType(ResourceType.SKILL);
        roleGrant.setResourceId("sk_2");
        roleGrant.setTargetType(GrantTargetType.ROLE);
        roleGrant.setTargetId("member");
        roleGrant.setIncludeSubdepartments(false);
        roleGrant.setCreatedAt(Instant.now());
        when(grantMapper.selectList(any())).thenReturn(List.of(roleGrant));

        List<ResourceAccessTarget> filtered = service.filterReadableTargets(
                "u_mem", ResourceType.SKILL, List.of(companyTarget, deptTarget));
        assertThat(filtered).hasSize(2);
        assertThat(service.filterReadableTargets("u_mem", ResourceType.SKILL, List.of())).isEmpty();
    }

    @Test
    void resolveAndValidateVisibility_andGrantCrud() {
        // Unsupported personal scope for SUBAGENT
        assertThatThrownBy(() -> service.resolveAndValidateVisibility(
                "u_admin", ResourceType.SUBAGENT, VisibilityScope.PERSONAL, null, null, true, null, false))
                .isInstanceOf(DomainException.class)
                .hasMessage("visibility_scope_unsupported");

        // Department required
        assertThatThrownBy(() -> service.resolveAndValidateVisibility(
                "u_admin", ResourceType.SUBAGENT, VisibilityScope.DEPARTMENT, "  ", null, true, null, false))
                .isInstanceOf(DomainException.class)
                .hasMessage("owner_department_required");

        // Owner dept not allowed on company scope
        assertThatThrownBy(() -> service.resolveAndValidateVisibility(
                "u_admin", ResourceType.SUBAGENT, VisibilityScope.COMPANY, "d1", null, true, null, false))
                .isInstanceOf(DomainException.class)
                .hasMessage("owner_department_not_allowed");

        // Grants not allowed on company scope
        assertThatThrownBy(() -> service.resolveAndValidateVisibility(
                "u_admin", ResourceType.SUBAGENT, VisibilityScope.COMPANY, null,
                List.of(new VisibilityGrantInput(GrantTargetType.ROLE, "member", false)), true, null, false))
                .isInstanceOf(DomainException.class)
                .hasMessage("visibility_grants_not_allowed");

        // Super admin creating department resource with default grant
        when(userMapper.selectOne(any())).thenReturn(user("u_admin", "super_admin", "active"));
        when(userDepartmentMapper.selectList(any())).thenReturn(List.of());
        when(departmentMapper.selectList(any())).thenReturn(List.of(dept("d1", "/d1/", "active")));

        ResolvedVisibilityConfig defCfg = service.resolveAndValidateVisibility(
                "u_admin", ResourceType.SUBAGENT, VisibilityScope.DEPARTMENT, "d1", null, true, null, false);
        assertThat(defCfg.grants()).hasSize(1);
        assertThat(defCfg.grants().get(0).includeSubdepartments()).isTrue();

        // Explicit grants validation: duplicate, invalid role, valid role + dept
        assertThatThrownBy(() -> service.resolveAndValidateVisibility(
                "u_admin", ResourceType.SUBAGENT, VisibilityScope.DEPARTMENT, "d1",
                List.of(
                        new VisibilityGrantInput(GrantTargetType.ROLE, "member", false),
                        new VisibilityGrantInput(GrantTargetType.ROLE, "member", false)),
                true, null, false))
                .isInstanceOf(DomainException.class)
                .hasMessage("visibility_grant_duplicate");

        assertThatThrownBy(() -> service.resolveAndValidateVisibility(
                "u_admin", ResourceType.SUBAGENT, VisibilityScope.DEPARTMENT, "d1",
                List.of(new VisibilityGrantInput(GrantTargetType.ROLE, "bad_role", false)),
                true, null, false))
                .isInstanceOf(DomainException.class)
                .hasMessage("visibility_grant_role_invalid");

        ResolvedVisibilityConfig explicit = service.resolveAndValidateVisibility(
                "u_admin", ResourceType.SUBAGENT, VisibilityScope.DEPARTMENT, "d1",
                List.of(
                        new VisibilityGrantInput(GrantTargetType.ROLE, "member", false),
                        new VisibilityGrantInput(GrantTargetType.DEPARTMENT, "d1", true)),
                true, null, false);
        assertThat(explicit.grants()).hasSize(2);

        // replaceResourceGrants + listGrantsForResources
        List<VisibilityGrant> saved = service.replaceResourceGrants(
                ResourceType.SUBAGENT, "sub_1", explicit.grants());
        assertThat(saved).hasSize(2);
        verify(grantMapper).delete(any());
        assertThat(service.listGrantsForResources(ResourceType.SUBAGENT, List.of())).isEqualTo(Map.of());
    }
}
