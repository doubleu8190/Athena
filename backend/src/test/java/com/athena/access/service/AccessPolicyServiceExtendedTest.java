package com.athena.access.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.access.AccessPostgresTestSupport;
import com.athena.access.enums.GrantTargetType;
import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.access.model.AccessModels.ResolvedVisibilityConfig;
import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.model.AccessModels.UserAccessSnapshot;
import com.athena.access.model.AccessModels.VisibilityGrant;
import com.athena.access.model.AccessModels.VisibilityGrantInput;
import com.athena.org.enums.DepartmentStatus;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.web.DomainException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class AccessPolicyServiceExtendedTest {

    @Test
    void getUserSnapshotHandlesNullMissingInactiveAndDeptAdminSubtree() throws Exception {
        AccessPostgresTestSupport.withIsolatedSchema("it_access_snap", ctx -> {
            Instant now = ctx.clock().instant();
            AccessPolicyService service = ctx.accessPolicyService();

            assertThat(service.getUserSnapshot(null)).isNull();
            assertThat(service.getUserSnapshot("  ")).isNull();
            assertThat(service.getUserSnapshot("u_missing")).isNull();
            assertThat(service.getSnapshotCacheStats().misses()).isEqualTo(1L);
            assertThat(service.getSnapshotCacheStats().size()).isEqualTo(1);
            assertThat(service.getUserSnapshot("u_missing")).isNull();
            assertThat(service.getSnapshotCacheStats().hits()).isEqualTo(1L);

            AccessPostgresTestSupport.seedUser(
                    ctx.jdbc(), "u_root", "root@example.com",
                    UserRole.SUPER_ADMIN, UserStatus.ACTIVE, now);
            AccessPostgresTestSupport.seedUser(
                    ctx.jdbc(), "u_missing", "missing@example.com",
                    UserRole.MEMBER, UserStatus.ACTIVE, now);
            assertThat(service.getUserSnapshot("u_missing")).isNull();
            service.evictUserSnapshot("u_missing");
            assertThat(service.getUserSnapshot("u_missing")).isNotNull();
            AccessPostgresTestSupport.seedUser(
                    ctx.jdbc(), "u_dis", "dis@example.com",
                    UserRole.MEMBER, UserStatus.DISABLED, now);
            UserAccessSnapshot disSnap = service.getUserSnapshot("u_dis");
            assertThat(disSnap).isNotNull();
            assertThat(disSnap.isActive()).isFalse();

            AccessPostgresTestSupport.seedUser(
                    ctx.jdbc(), "u_da", "da@example.com",
                    UserRole.DEPT_ADMIN, UserStatus.ACTIVE, now);
            AccessPostgresTestSupport.seedDepartment(
                    ctx.jdbc(), "d_root", "ext_root", "Root",
                    "/d_root/", DepartmentStatus.ACTIVE, now);
            AccessPostgresTestSupport.seedDepartment(
                    ctx.jdbc(), "d_child", "ext_child", "Child",
                    "/d_root/d_child/", DepartmentStatus.ACTIVE, now);
            AccessPostgresTestSupport.seedDepartment(
                    ctx.jdbc(), "d_grand", "ext_grand", "Grand",
                    "/d_root/d_child/d_grand/", DepartmentStatus.ACTIVE, now);
            AccessPostgresTestSupport.seedUserDepartment(ctx.jdbc(), "u_da", "d_child", true);
            AccessPostgresTestSupport.seedDeptAdminScope(
                    ctx.jdbc(), "u_da", "d_child", true, "u_root", now);

            UserAccessSnapshot snap = service.getUserSnapshot("u_da");
            assertThat(snap).isNotNull();
            assertThat(snap.directDepartmentIds()).containsExactly("d_child");
            assertThat(snap.ancestorDepartmentIds()).containsExactlyInAnyOrder("d_child", "d_root");
            assertThat(snap.managedDepartmentIds()).containsExactlyInAnyOrder("d_child", "d_grand");
            assertThat(snap.subtreeManagedDepartmentIds())
                    .containsExactlyInAnyOrder("d_child", "d_grand");
        });
    }

    @Test
    void canReadFilterRequireAndManageEnforceBoundaries() throws Exception {
        AccessPostgresTestSupport.withIsolatedSchema("it_access_bnd", ctx -> {
            Instant now = ctx.clock().instant();
            AccessPolicyService service = ctx.accessPolicyService();

            AccessPostgresTestSupport.seedUser(
                    ctx.jdbc(), "u_mem", "mem@example.com",
                    UserRole.MEMBER, UserStatus.ACTIVE, now);
            AccessPostgresTestSupport.seedDepartment(
                    ctx.jdbc(), "d_1", "ext_d1", "Dept 1",
                    "/d_1/", DepartmentStatus.ACTIVE, now);
            AccessPostgresTestSupport.seedUserDepartment(ctx.jdbc(), "u_mem", "d_1", true);

            ResourceAccessTarget companyTarget = new ResourceAccessTarget(
                    ResourceType.SKILL, "sk_1", VisibilityScope.COMPANY, null, null);
            ResourceAccessTarget deptTarget = new ResourceAccessTarget(
                    ResourceType.SKILL, "sk_2", VisibilityScope.DEPARTMENT, null, "d_1");

            assertThat(service.canReadTarget("u_mem", companyTarget)).isTrue();
            assertThat(service.canManageResource("u_mem", null)).isFalse();
            assertThat(service.canManageResource("u_mem", companyTarget)).isFalse();
            assertThat(service.canCreateResource(
                    "u_mem", ResourceType.KNOWLEDGE_BASE, VisibilityScope.PERSONAL, null)).isTrue();

            assertThatThrownBy(() -> service.requireManageable("u_mem", companyTarget, "skill_not_found"))
                    .isInstanceOf(DomainException.class)
                    .hasMessage("permission_denied")
                    .extracting(e -> ((DomainException) e).getStatus())
                    .isEqualTo(HttpStatus.FORBIDDEN);

            assertThatThrownBy(() -> service.requireReadableOrNotFound("u_mem", deptTarget, "skill_not_found"))
                    .isInstanceOf(DomainException.class)
                    .hasMessage("skill_not_found")
                    .extracting(e -> ((DomainException) e).getStatus())
                    .isEqualTo(HttpStatus.NOT_FOUND);
            assertThatThrownBy(() -> service.requireManageable("u_mem", deptTarget, "skill_not_found"))
                    .isInstanceOf(DomainException.class)
                    .hasMessage("skill_not_found");

            service.replaceResourceGrants(
                    ResourceType.SKILL,
                    "sk_2",
                    List.of(new VisibilityGrantInput(GrantTargetType.ROLE, "member", false)));

            List<ResourceAccessTarget> filtered = service.filterReadableTargets(
                    "u_mem", ResourceType.SKILL, List.of(companyTarget, deptTarget));
            assertThat(filtered).containsExactly(companyTarget, deptTarget);
            assertThat(service.filterReadableTargets("u_mem", ResourceType.SKILL, List.of())).isEmpty();

            List<ResourceAccessTarget> supportFiltered = ScopedResourceSupport.filterReadable(
                    service,
                    "u_mem",
                    ResourceType.SKILL,
                    List.of(companyTarget, deptTarget),
                    t -> t,
                    ResourceAccessTarget::resourceId);
            assertThat(supportFiltered).containsExactly(companyTarget, deptTarget);
        });
    }

    @Test
    void resolveAndValidateVisibilityAndGrantCrudPersistInPostgres() throws Exception {
        AccessPostgresTestSupport.withIsolatedSchema("it_access_crud", ctx -> {
            Instant now = ctx.clock().instant();
            AccessPolicyService service = ctx.accessPolicyService();

            AccessPostgresTestSupport.seedUser(
                    ctx.jdbc(), "u_admin", "admin@example.com",
                    UserRole.SUPER_ADMIN, UserStatus.ACTIVE, now);
            AccessPostgresTestSupport.seedUser(
                    ctx.jdbc(), "u_da", "da@example.com",
                    UserRole.DEPT_ADMIN, UserStatus.ACTIVE, now);
            AccessPostgresTestSupport.seedUser(
                    ctx.jdbc(), "u_d1_mem", "d1mem@example.com",
                    UserRole.MEMBER, UserStatus.ACTIVE, now);
            AccessPostgresTestSupport.seedUser(
                    ctx.jdbc(), "u_d2_mem", "d2mem@example.com",
                    UserRole.MEMBER, UserStatus.ACTIVE, now);
            AccessPostgresTestSupport.seedDepartment(
                    ctx.jdbc(), "d1", "ext_d1", "Dept 1",
                    "/d1/", DepartmentStatus.ACTIVE, now);
            AccessPostgresTestSupport.seedDepartment(
                    ctx.jdbc(), "d2", "ext_d2", "Dept 2",
                    "/d2/", DepartmentStatus.ACTIVE, now);
            AccessPostgresTestSupport.seedDepartment(
                    ctx.jdbc(), "d_archived", "ext_arch", "Archived",
                    "/d_archived/", DepartmentStatus.ARCHIVED, now);
            AccessPostgresTestSupport.seedUserDepartment(ctx.jdbc(), "u_d1_mem", "d1", true);
            AccessPostgresTestSupport.seedUserDepartment(ctx.jdbc(), "u_d2_mem", "d2", true);
            AccessPostgresTestSupport.seedDeptAdminScope(
                    ctx.jdbc(), "u_da", "d1", false, "u_admin", now);

            assertThatThrownBy(() -> service.resolveAndValidateVisibility(
                    "u_admin", ResourceType.SUBAGENT, VisibilityScope.PERSONAL,
                    null, null, true, null, false))
                    .isInstanceOf(DomainException.class)
                    .hasMessage("visibility_scope_unsupported");

            assertThatThrownBy(() -> service.resolveAndValidateVisibility(
                    "u_admin", ResourceType.SUBAGENT, VisibilityScope.DEPARTMENT,
                    "  ", null, true, null, false))
                    .isInstanceOf(DomainException.class)
                    .hasMessage("owner_department_required");

            assertThatThrownBy(() -> service.resolveAndValidateVisibility(
                    "u_admin", ResourceType.SUBAGENT, VisibilityScope.COMPANY,
                    "d1", null, true, null, false))
                    .isInstanceOf(DomainException.class)
                    .hasMessage("owner_department_not_allowed");

            assertThatThrownBy(() -> service.resolveAndValidateVisibility(
                    "u_admin", ResourceType.SUBAGENT, VisibilityScope.COMPANY, null,
                    List.of(new VisibilityGrantInput(GrantTargetType.ROLE, "member", false)),
                    true, null, false))
                    .isInstanceOf(DomainException.class)
                    .hasMessage("visibility_grants_not_allowed");

            ResolvedVisibilityConfig defCfg = service.resolveAndValidateVisibility(
                    "u_admin", ResourceType.SUBAGENT, VisibilityScope.DEPARTMENT,
                    "d1", null, true, null, false);
            assertThat(defCfg.grants()).hasSize(1);
            assertThat(defCfg.grants().get(0).includeSubdepartments()).isTrue();

            ResourceAccessTarget existingDeptTarget = new ResourceAccessTarget(
                    ResourceType.SUBAGENT, "sub_1", VisibilityScope.DEPARTMENT, "u_admin", "d1");
            ResolvedVisibilityConfig preserved = service.resolveAndValidateVisibility(
                    "u_admin", ResourceType.SUBAGENT, VisibilityScope.DEPARTMENT,
                    "d1", null, false, existingDeptTarget, true);
            assertThat(preserved.grants()).isNull();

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

            assertThatThrownBy(() -> service.resolveAndValidateVisibility(
                    "u_da", ResourceType.KNOWLEDGE_BASE, VisibilityScope.DEPARTMENT, "d1",
                    List.of(new VisibilityGrantInput(GrantTargetType.ROLE, "member", false)),
                    true, null, false))
                    .isInstanceOf(DomainException.class)
                    .hasMessage("visibility_grant_forbidden");

            assertThatThrownBy(() -> service.resolveAndValidateVisibility(
                    "u_da", ResourceType.KNOWLEDGE_BASE, VisibilityScope.DEPARTMENT, "d1",
                    List.of(new VisibilityGrantInput(GrantTargetType.DEPARTMENT, "d1", true)),
                    true, null, false))
                    .isInstanceOf(DomainException.class)
                    .hasMessage("visibility_grant_forbidden");

            assertThatThrownBy(() -> service.resolveAndValidateVisibility(
                    "u_admin", ResourceType.SUBAGENT, VisibilityScope.DEPARTMENT, "d1",
                    List.of(new VisibilityGrantInput(GrantTargetType.DEPARTMENT, "d_archived", false)),
                    true, null, false))
                    .isInstanceOf(DomainException.class)
                    .hasMessage("visibility_grant_department_not_found");

            ResolvedVisibilityConfig explicit = service.resolveAndValidateVisibility(
                    "u_admin", ResourceType.SUBAGENT, VisibilityScope.DEPARTMENT, "d1",
                    List.of(
                            new VisibilityGrantInput(GrantTargetType.ROLE, "member", false),
                            new VisibilityGrantInput(GrantTargetType.DEPARTMENT, "d1", true)),
                    true, null, false);
            assertThat(explicit.grants()).hasSize(2);

            // 先写入旧授权（仅 d2 可读），确认依赖旧授权的 u_d2_mem 可读、u_d1_mem 不可读
            service.replaceResourceGrants(
                    ResourceType.SUBAGENT,
                    "sub_1",
                    List.of(new VisibilityGrantInput(GrantTargetType.DEPARTMENT, "d2", false)));
            assertThat(service.canReadTarget("u_d2_mem", existingDeptTarget)).isTrue();
            assertThat(service.canReadTarget("u_d1_mem", existingDeptTarget)).isFalse();

            // 替换为新授权（ROLE:member + DEPARTMENT:d1），旧 d2 授权应被撤销
            ctx.clock().advanceSeconds(120);
            Instant grantTime = ctx.clock().instant();
            List<VisibilityGrant> saved = service.replaceResourceGrants(
                    ResourceType.SUBAGENT, "sub_1", explicit.grants());
            assertThat(saved).hasSize(2);
            assertThat(saved).allSatisfy(g -> assertThat(g.createdAt()).isEqualTo(grantTime));
            List<VisibilityGrant> afterFirstReplace = service.listGrants(ResourceType.SUBAGENT, "sub_1");
            assertThat(afterFirstReplace).hasSize(2);
            assertThat(afterFirstReplace).noneMatch(g -> "d2".equals(g.targetId()));
            assertThat(service.listGrantsForResources(ResourceType.SUBAGENT, List.of("sub_1"))
                    .get("sub_1")).hasSize(2);
            assertThat(service.listGrantsForResources(ResourceType.SUBAGENT, List.of()))
                    .isEqualTo(Map.of());
            assertThat(service.canReadTarget("u_d1_mem", existingDeptTarget)).isTrue();
            assertThat(service.canReadTarget("u_d2_mem", existingDeptTarget)).isTrue();

            // 再次替换为仅 DEPARTMENT:d1，依赖旧 ROLE:member 授权的 u_d2_mem 必须失去读取权限
            service.replaceResourceGrants(
                    ResourceType.SUBAGENT,
                    "sub_1",
                    List.of(new VisibilityGrantInput(GrantTargetType.DEPARTMENT, "d1", true)));
            List<VisibilityGrant> afterSecondReplace = service.listGrants(ResourceType.SUBAGENT, "sub_1");
            assertThat(afterSecondReplace)
                    .extracting(VisibilityGrant::targetType, VisibilityGrant::targetId)
                    .containsExactly(org.assertj.core.groups.Tuple.tuple(GrantTargetType.DEPARTMENT, "d1"));
            assertThat(service.canReadTarget("u_d1_mem", existingDeptTarget)).isTrue();
            assertThat(service.canReadTarget("u_d2_mem", existingDeptTarget)).isFalse();

            service.deleteResourceGrants(ResourceType.SUBAGENT, "sub_1");
            assertThat(service.listGrants(ResourceType.SUBAGENT, "sub_1")).isEmpty();
            assertThat(service.canReadTarget("u_d1_mem", existingDeptTarget)).isFalse();
        });
    }
}
