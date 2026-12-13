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
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserRole;
import com.athena.security.enums.UserStatus;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.web.DomainException;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class AccessPolicyServiceTest {

    @Test
    void evaluatorHandlesPathParsingAndGrantRulesOffline() {
        assertThat(AccessPolicyEvaluator.parseDepartmentPathIds(null)).isEmpty();
        assertThat(AccessPolicyEvaluator.parseDepartmentPathIds("")).isEmpty();
        assertThat(AccessPolicyEvaluator.parseDepartmentPathIds("/dept_root/dept_rd/dept_rd/"))
                .containsExactly("dept_root", "dept_rd");

        UserAccessSnapshot memberSnap = new UserAccessSnapshot(
                "usr_m1",
                UserRole.MEMBER,
                true,
                Set.of("dept_platform"),
                Set.of("dept_root", "dept_rd", "dept_platform"),
                Set.of(),
                Set.of());
        ResourceAccessTarget deptTarget = new ResourceAccessTarget(
                ResourceType.KNOWLEDGE_BASE, "kb_1", VisibilityScope.DEPARTMENT, "usr_owner", "dept_rd");

        VisibilityGrant subDeptGrant = new VisibilityGrant(
                "rvg_1", ResourceType.KNOWLEDGE_BASE, "kb_1",
                GrantTargetType.DEPARTMENT, "dept_rd", true, Instant.EPOCH);
        VisibilityGrant directOnlyGrant = new VisibilityGrant(
                "rvg_2", ResourceType.KNOWLEDGE_BASE, "kb_1",
                GrantTargetType.DEPARTMENT, "dept_rd", false, Instant.EPOCH);
        VisibilityGrant roleGrant = new VisibilityGrant(
                "rvg_3", ResourceType.KNOWLEDGE_BASE, "kb_1",
                GrantTargetType.ROLE, "member", false, Instant.EPOCH);

        assertThat(AccessPolicyEvaluator.evaluateCanRead(
                memberSnap, deptTarget, List.of(subDeptGrant), Set.of("dept_rd"))).isTrue();
        assertThat(AccessPolicyEvaluator.evaluateCanRead(
                memberSnap, deptTarget, List.of(subDeptGrant), Set.of())).isFalse();
        assertThat(AccessPolicyEvaluator.evaluateCanRead(
                memberSnap, deptTarget, List.of(directOnlyGrant), Set.of("dept_rd"))).isFalse();
        assertThat(AccessPolicyEvaluator.evaluateCanRead(
                memberSnap, deptTarget, List.of(roleGrant), Set.of())).isTrue();

        assertThat(AccessPolicyEvaluator.evaluateCanManage(
                memberSnap, ResourceType.SUBAGENT, VisibilityScope.PERSONAL, "usr_m1", null)).isFalse();
        assertThat(AccessPolicyEvaluator.evaluateCanManage(
                memberSnap, ResourceType.SKILL, VisibilityScope.PERSONAL, "usr_m1", null)).isTrue();
    }

    @Test
    void scopedResourceSupportGuardsAdminVersionAndInputsOffline() {
        AuthContext memberCtx = new AuthContext(
                new AuthUser(
                        "usr_m1", "m1@example.com", "Member",
                        UserStatus.ACTIVE, UserRole.MEMBER, AuthProvider.LOCAL,
                        null, null, Instant.EPOCH, Instant.EPOCH),
                "sess_1");
        AuthContext deptAdminCtx = new AuthContext(
                new AuthUser(
                        "usr_da", "da@example.com", "Dept Admin",
                        UserStatus.ACTIVE, UserRole.DEPT_ADMIN, AuthProvider.LOCAL,
                        null, null, Instant.EPOCH, Instant.EPOCH),
                "sess_2");

        assertThatThrownBy(() -> ScopedResourceSupport.requireAdminOrDeptAdmin(memberCtx))
                .isInstanceOf(DomainException.class)
                .hasMessage("admin_required");
        ScopedResourceSupport.requireAdminOrDeptAdmin(deptAdminCtx);

        assertThatThrownBy(() -> ScopedResourceSupport.requireSuperAdmin(deptAdminCtx, "super_only"))
                .isInstanceOf(DomainException.class)
                .hasMessage("super_only");

        assertThatThrownBy(() -> ScopedResourceSupport.requireFound((Object) null, "item_not_found"))
                .isInstanceOf(DomainException.class)
                .hasMessage("item_not_found");
        assertThat(ScopedResourceSupport.requireFound(() -> "ok", "item_not_found")).isEqualTo("ok");

        assertThatThrownBy(() -> ScopedResourceSupport.requireVersionMatch(1, 2, "version_conflict"))
                .isInstanceOf(DomainException.class)
                .hasMessage("version_conflict");
        ScopedResourceSupport.requireVersionMatch(2, 2, "version_conflict");

        assertThat(ScopedResourceSupport.requireMaxLength("  hello  ", 5, "bad_input"))
                .isEqualTo("hello");
        assertThatThrownBy(() -> ScopedResourceSupport.requireMaxLength("toolong", 3, "bad_input"))
                .isInstanceOf(DomainException.class)
                .hasMessage("bad_input");
    }

    @Test
    void superAdminCanReadAndManageCompanyAndDepartmentResourcesButNotOthersPersonal()
            throws Exception {
        AccessPostgresTestSupport.withIsolatedSchema("it_access_sa", ctx -> {
            Instant now = ctx.clock().instant();
            AccessPostgresTestSupport.seedUser(
                    ctx.jdbc(), "usr_admin", "admin@example.com",
                    UserRole.SUPER_ADMIN, UserStatus.ACTIVE, now);

            AccessPolicyService service = ctx.accessPolicyService();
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
        });
    }

    @Test
    void deptAdminSnapshotExpandsSubtreeFiltersArchivedAncestorsAndCanManageSubdeptResource()
            throws Exception {
        AccessPostgresTestSupport.withIsolatedSchema("it_access_da", ctx -> {
            Instant now = ctx.clock().instant();
            AccessPostgresTestSupport.seedUser(
                    ctx.jdbc(), "usr_root", "root@example.com",
                    UserRole.SUPER_ADMIN, UserStatus.ACTIVE, now);
            AccessPostgresTestSupport.seedUser(
                    ctx.jdbc(), "usr_rd_admin", "rd_admin@example.com",
                    UserRole.DEPT_ADMIN, UserStatus.ACTIVE, now);

            AccessPostgresTestSupport.seedDepartment(
                    ctx.jdbc(), "dept_archived", "ext_arch", "Archived",
                    "/dept_archived/", DepartmentStatus.ARCHIVED, now);
            AccessPostgresTestSupport.seedDepartment(
                    ctx.jdbc(), "dept_root", "ext_root", "Root",
                    "/dept_archived/dept_root/", DepartmentStatus.ACTIVE, now);
            AccessPostgresTestSupport.seedDepartment(
                    ctx.jdbc(), "dept_rd", "ext_rd", "RD",
                    "/dept_archived/dept_root/dept_rd/", DepartmentStatus.ACTIVE, now);
            AccessPostgresTestSupport.seedDepartment(
                    ctx.jdbc(), "dept_platform", "ext_plat", "Platform",
                    "/dept_archived/dept_root/dept_rd/dept_platform/", DepartmentStatus.ACTIVE, now);

            AccessPostgresTestSupport.seedUserDepartment(ctx.jdbc(), "usr_rd_admin", "dept_rd", true);
            AccessPostgresTestSupport.seedDeptAdminScope(
                    ctx.jdbc(), "usr_rd_admin", "dept_rd", true, "usr_root", now);

            UserAccessSnapshot snapshot = ctx.accessPolicyService().getUserSnapshot("usr_rd_admin");
            assertThat(snapshot).isNotNull();
            assertThat(snapshot.directDepartmentIds()).containsExactly("dept_rd");
            assertThat(snapshot.ancestorDepartmentIds())
                    .containsExactlyInAnyOrder("dept_root", "dept_rd");
            assertThat(snapshot.managedDepartmentIds())
                    .containsExactlyInAnyOrder("dept_rd", "dept_platform");
            assertThat(snapshot.subtreeManagedDepartmentIds())
                    .containsExactlyInAnyOrder("dept_rd", "dept_platform");

            ResourceAccessTarget subDeptKb = new ResourceAccessTarget(
                    ResourceType.KNOWLEDGE_BASE, "kb_1", VisibilityScope.DEPARTMENT,
                    "someone", "dept_platform");
            assertThat(AccessPolicyEvaluator.evaluateCanManage(
                            snapshot,
                            subDeptKb.resourceType(),
                            subDeptKb.visibilityScope(),
                            subDeptKb.ownerId(),
                            subDeptKb.ownerDepartmentId()))
                    .isTrue();
        });
    }

    @Test
    void requireReadableOrNotFoundThrows404ForUnauthorizedPersonalResource() throws Exception {
        AccessPostgresTestSupport.withIsolatedSchema("it_access_404", ctx -> {
            Instant now = ctx.clock().instant();
            AccessPostgresTestSupport.seedUser(
                    ctx.jdbc(), "usr_m1", "m1@example.com",
                    UserRole.MEMBER, UserStatus.ACTIVE, now);

            ResourceAccessTarget otherPrivate = new ResourceAccessTarget(
                    ResourceType.SKILL, "skl_secret", VisibilityScope.PERSONAL, "usr_other", null);

            assertThatThrownBy(() -> ctx.accessPolicyService()
                    .requireReadableOrNotFound("usr_m1", otherPrivate, "skill_not_found"))
                    .isInstanceOf(DomainException.class)
                    .satisfies(ex -> {
                        DomainException de = (DomainException) ex;
                        assertThat(de.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
                        assertThat(de.getCode()).isEqualTo("skill_not_found");
                    });
        });
    }

    @Test
    void resolveVisibilityValidatesDefaultGrantForDeptAdmin() throws Exception {
        AccessPostgresTestSupport.withIsolatedSchema("it_access_def", ctx -> {
            Instant now = ctx.clock().instant();
            AccessPostgresTestSupport.seedUser(
                    ctx.jdbc(), "usr_root", "root@example.com",
                    UserRole.SUPER_ADMIN, UserStatus.ACTIVE, now);
            AccessPostgresTestSupport.seedUser(
                    ctx.jdbc(), "usr_fin_admin", "fin@example.com",
                    UserRole.DEPT_ADMIN, UserStatus.ACTIVE, now);
            AccessPostgresTestSupport.seedDepartment(
                    ctx.jdbc(), "dept_fin", "ext_fin", "Finance",
                    "/dept_root/dept_fin/", DepartmentStatus.ACTIVE, now);
            AccessPostgresTestSupport.seedDeptAdminScope(
                    ctx.jdbc(), "usr_fin_admin", "dept_fin", false, "usr_root", now);

            ResolvedVisibilityConfig config = ctx.accessPolicyService().resolveAndValidateVisibility(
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
                    .containsExactly(new VisibilityGrantInput(
                            GrantTargetType.DEPARTMENT, "dept_fin", false));
        });
    }
}
