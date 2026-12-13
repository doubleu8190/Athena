package com.athena.access.service;



import com.athena.security.enums.UserStatus;
import com.athena.org.enums.DepartmentStatus;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.athena.access.model.AccessModels.ResolvedVisibilityConfig;
import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.model.AccessModels.UserAccessSnapshot;
import com.athena.access.model.AccessModels.VisibilityGrantInput;
import com.athena.org.entity.DepartmentEntity;
import com.athena.org.mapper.DepartmentMapper;
import com.athena.org.entity.DeptAdminScopeEntity;
import com.athena.org.mapper.DeptAdminScopeMapper;
import com.athena.org.entity.UserDepartmentEntity;
import com.athena.org.mapper.UserDepartmentMapper;
import com.athena.org.entity.UserEntity;
import com.athena.org.mapper.UserMapper;
import com.athena.security.enums.UserRole;
import com.athena.web.DomainException;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import com.athena.access.mapper.ResourceVisibilityGrantMapper;
import com.athena.access.enums.GrantTargetType;
import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;

class AccessPolicyServiceTest {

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
                userMapper,
                departmentMapper,
                userDepartmentMapper,
                deptAdminScopeMapper,
                grantMapper);
    }

    @Test
    void superAdminCanReadAndManageCompanyAndDepartmentResourcesButNotOthersPersonal() {
        UserEntity admin = activeUser("usr_admin", UserRole.SUPER_ADMIN);
        when(userMapper.selectOne(any())).thenReturn(admin);
        when(userDepartmentMapper.selectList(any())).thenReturn(List.of());

        UserAccessSnapshot snapshot = service.getUserSnapshot("usr_admin");
        assertThat(snapshot).isNotNull();
        assertThat(snapshot.role()).isEqualTo(UserRole.SUPER_ADMIN);

        ResourceAccessTarget companyTarget = new ResourceAccessTarget(
                ResourceType.SKILL, "skl_company", VisibilityScope.COMPANY, "other_user", null);
        assertThat(service.canReadTarget(snapshot, companyTarget)).isTrue();
        assertThat(service.canManageResource("usr_admin", companyTarget)).isTrue();

        ResourceAccessTarget deptTarget = new ResourceAccessTarget(
                ResourceType.KNOWLEDGE_BASE,
                "kb_dept",
                VisibilityScope.DEPARTMENT,
                "other_user",
                "dept_rd");
        assertThat(service.canReadTarget(snapshot, deptTarget)).isTrue();
        assertThat(service.canManageResource("usr_admin", deptTarget)).isTrue();

        ResourceAccessTarget otherPersonal = new ResourceAccessTarget(
                ResourceType.SKILL, "skl_1", VisibilityScope.PERSONAL, "other_user", null);
        assertThat(service.canReadTarget(snapshot, otherPersonal)).isFalse();
        assertThat(service.canManageResource("usr_admin", otherPersonal)).isFalse();
    }

    @Test
    void deptAdminSnapshotExpandsSubtreeAndCanManageSubdeptResource() {
        UserEntity deptAdmin = activeUser("usr_rd_admin", UserRole.DEPT_ADMIN);
        when(userMapper.selectOne(any())).thenReturn(deptAdmin);

        UserDepartmentEntity ud = new UserDepartmentEntity();
        ud.setUserId("usr_rd_admin");
        ud.setDepartmentId("dept_rd");
        when(userDepartmentMapper.selectList(any())).thenReturn(List.of(ud));

        DepartmentEntity rd = activeDept("dept_rd", "/dept_root/dept_rd/");
        DepartmentEntity platform = activeDept("dept_platform", "/dept_root/dept_rd/dept_platform/");
        DepartmentEntity root = activeDept("dept_root", "/dept_root/");

        DeptAdminScopeEntity scope = new DeptAdminScopeEntity();
        scope.setUserId("usr_rd_admin");
        scope.setDepartmentId("dept_rd");
        scope.setIncludeSubdepartments(true);
        when(deptAdminScopeMapper.selectList(any())).thenReturn(List.of(scope));

        when(departmentMapper.selectList(any()))
                .thenReturn(List.of(rd)) // activeMemberDepts
                .thenReturn(List.of(root)) // extraAncestors
                .thenReturn(List.of(rd)) // activeScopedDepts
                .thenReturn(List.of(root, rd, platform)); // allActive

        UserAccessSnapshot snapshot = service.getUserSnapshot("usr_rd_admin");
        assertThat(snapshot.managedDepartmentIds()).containsExactlyInAnyOrder("dept_rd", "dept_platform");
        assertThat(snapshot.subtreeManagedDepartmentIds()).containsExactlyInAnyOrder("dept_rd", "dept_platform");
        assertThat(snapshot.ancestorDepartmentIds()).containsExactlyInAnyOrder("dept_root", "dept_rd");

        ResourceAccessTarget subDeptKb = new ResourceAccessTarget(
                ResourceType.KNOWLEDGE_BASE, "kb_1", VisibilityScope.DEPARTMENT, "someone", "dept_platform");
        assertThat(AccessPolicyEvaluator.evaluateCanManage(
                        snapshot,
                        subDeptKb.resourceType(),
                        subDeptKb.visibilityScope(),
                        subDeptKb.ownerId(),
                        subDeptKb.ownerDepartmentId()))
                .isTrue();
    }

    @Test
    void requireReadableOrNotFoundThrows404ForUnauthorizedPersonalResource() {
        UserEntity member = activeUser("usr_m1", UserRole.MEMBER);
        when(userMapper.selectOne(any())).thenReturn(member);
        when(userDepartmentMapper.selectList(any())).thenReturn(List.of());

        ResourceAccessTarget otherPrivate = new ResourceAccessTarget(
                ResourceType.SKILL, "skl_secret", VisibilityScope.PERSONAL, "usr_other", null);

        assertThatThrownBy(() -> service.requireReadableOrNotFound("usr_m1", otherPrivate, "skill_not_found"))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> {
                    DomainException de = (DomainException) ex;
                    assertThat(de.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
                    assertThat(de.getCode()).isEqualTo("skill_not_found");
                });
    }

    @Test
    void resolveVisibilityValidatesDefaultGrantForDeptAdmin() {
        UserEntity deptAdmin = activeUser("usr_fin_admin", UserRole.DEPT_ADMIN);
        when(userMapper.selectOne(any())).thenReturn(deptAdmin);
        when(userDepartmentMapper.selectList(any())).thenReturn(List.of());

        DeptAdminScopeEntity scope = new DeptAdminScopeEntity();
        scope.setUserId("usr_fin_admin");
        scope.setDepartmentId("dept_fin");
        scope.setIncludeSubdepartments(false);
        when(deptAdminScopeMapper.selectList(any())).thenReturn(List.of(scope));

        DepartmentEntity fin = activeDept("dept_fin", "/dept_root/dept_fin/");
        when(departmentMapper.selectList(any())).thenReturn(List.of(fin));

        ResolvedVisibilityConfig config = service.resolveAndValidateVisibility(
                "usr_fin_admin",
                ResourceType.KNOWLEDGE_BASE,
                VisibilityScope.DEPARTMENT,
                "dept_fin",
                null,
                true,
                null,
                false);

        assertThat(config.visibilityScope()).isEqualTo(VisibilityScope.DEPARTMENT);
        assertThat(config.ownerDepartmentId()).isEqualTo("dept_fin");
        assertThat(config.grants())
                .containsExactly(new VisibilityGrantInput(GrantTargetType.DEPARTMENT, "dept_fin", false));
    }

    private static UserEntity activeUser(String id, UserRole role) {
        UserEntity user = new UserEntity();
        user.setId(id);
        user.setRole(role);
        user.setStatus(UserStatus.ACTIVE);
        return user;
    }

    private static DepartmentEntity activeDept(String id, String path) {
        DepartmentEntity dept = new DepartmentEntity();
        dept.setId(id);
        dept.setPath(path);
        dept.setStatus(DepartmentStatus.ACTIVE);
        return dept;
    }
}
