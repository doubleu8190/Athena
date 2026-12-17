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
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class AccessPolicyServiceTest {

    @Test
    void evaluatorHandlesPathParsingAndGrantRulesOffline() {
        assertThat(AccessPolicyService.parseDepartmentPathIds(null)).isEmpty();
        assertThat(AccessPolicyService.parseDepartmentPathIds("")).isEmpty();
        assertThat(AccessPolicyService.parseDepartmentPathIds("/dept_root/dept_rd/dept_rd/"))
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

        assertThat(AccessPolicyService.evaluateCanRead(
                memberSnap, deptTarget, List.of(subDeptGrant), Set.of("dept_rd"))).isTrue();
        assertThat(AccessPolicyService.evaluateCanRead(
                memberSnap, deptTarget, List.of(subDeptGrant), Set.of())).isFalse();
        assertThat(AccessPolicyService.evaluateCanRead(
                memberSnap, deptTarget, List.of(directOnlyGrant), Set.of("dept_rd"))).isFalse();
        assertThat(AccessPolicyService.evaluateCanRead(
                memberSnap, deptTarget, List.of(roleGrant), Set.of())).isTrue();

        assertThat(AccessPolicyService.evaluateCanManage(
                memberSnap, ResourceType.SUBAGENT, VisibilityScope.PERSONAL, "usr_m1", null)).isFalse();
        assertThat(AccessPolicyService.evaluateCanManage(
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
            assertThat(AccessPolicyService.evaluateCanManage(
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

    @Test
    void prefixPruningAndLikeEscapingHandleWildcardsAndRedundantSubpathsOffline() {
        assertThat(AccessPolicyService.pruneRedundantPrefixes(null)).isEmpty();
        assertThat(AccessPolicyService.pruneRedundantPrefixes(List.of())).isEmpty();
        assertThat(AccessPolicyService.pruneRedundantPrefixes(List.of(
                "/dept_root/dept_rd/dept_platform/",
                "/dept_root/dept_rd/",
                "/dept_root/dept_rd/",
                "/dept_root/dept_fin/")))
                .containsExactly("/dept_root/dept_rd/", "/dept_root/dept_fin/");

        assertThat(AccessPolicyService.escapeLikePrefix("/dept_rd/"))
                .isEqualTo("/dept\\_rd/");
        assertThat(AccessPolicyService.escapeLikePrefix("/a%b\\c_d/"))
                .isEqualTo("/a\\%b\\\\c\\_d/");
    }

    @Test
    void deptAdminSubtreeExpansionEscapesUnderscoreAndSupportsMultipleDisjointSubtrees()
            throws Exception {
        AccessPostgresTestSupport.withIsolatedSchema("it_access_sub", ctx -> {
            Instant now = ctx.clock().instant();
            AccessPostgresTestSupport.seedUser(
                    ctx.jdbc(), "usr_root", "root@example.com",
                    UserRole.SUPER_ADMIN, UserStatus.ACTIVE, now);
            AccessPostgresTestSupport.seedUser(
                    ctx.jdbc(), "usr_multi_admin", "multi@example.com",
                    UserRole.DEPT_ADMIN, UserStatus.ACTIVE, now);

            AccessPostgresTestSupport.seedDepartment(
                    ctx.jdbc(), "dept_rd", "ext_rd", "RD",
                    "/dept_root/dept_rd/", DepartmentStatus.ACTIVE, now);
            AccessPostgresTestSupport.seedDepartment(
                    ctx.jdbc(), "dept_rd_sub", "ext_rd_sub", "RD Sub",
                    "/dept_root/dept_rd/dept_rd_sub/", DepartmentStatus.ACTIVE, now);
            AccessPostgresTestSupport.seedDepartment(
                    ctx.jdbc(), "dept_rd_archived", "ext_rd_arch", "RD Archived",
                    "/dept_root/dept_rd/dept_rd_archived/", DepartmentStatus.ARCHIVED, now);
            // 下划线若未转义，LIKE '/dept_root/dept_rd/%' 会误匹配 '/deptXroot/deptXrd/...'
            AccessPostgresTestSupport.seedDepartment(
                    ctx.jdbc(), "dept_lookalike", "ext_look", "Lookalike",
                    "/deptXroot/deptXrd/dept_lookalike/", DepartmentStatus.ACTIVE, now);
            AccessPostgresTestSupport.seedDepartment(
                    ctx.jdbc(), "dept_ops", "ext_ops", "Ops",
                    "/dept_root/dept_ops/", DepartmentStatus.ACTIVE, now);
            AccessPostgresTestSupport.seedDepartment(
                    ctx.jdbc(), "dept_ops_sub", "ext_ops_sub", "Ops Sub",
                    "/dept_root/dept_ops/dept_ops_sub/", DepartmentStatus.ACTIVE, now);

            AccessPostgresTestSupport.seedDeptAdminScope(
                    ctx.jdbc(), "usr_multi_admin", "dept_rd", true, "usr_root", now);
            AccessPostgresTestSupport.seedDeptAdminScope(
                    ctx.jdbc(), "usr_multi_admin", "dept_rd_sub", true, "usr_root", now);
            AccessPostgresTestSupport.seedDeptAdminScope(
                    ctx.jdbc(), "usr_multi_admin", "dept_ops", true, "usr_root", now);

            UserAccessSnapshot snapshot = ctx.accessPolicyService().getUserSnapshot("usr_multi_admin");
            assertThat(snapshot).isNotNull();
            assertThat(snapshot.managedDepartmentIds())
                    .containsExactlyInAnyOrder("dept_rd", "dept_rd_sub", "dept_ops", "dept_ops_sub");
            assertThat(snapshot.subtreeManagedDepartmentIds())
                    .containsExactlyInAnyOrder("dept_rd", "dept_rd_sub", "dept_ops", "dept_ops_sub");
            assertThat(snapshot.managedDepartmentIds())
                    .doesNotContain("dept_rd_archived", "dept_lookalike");
        });
    }

    @Test
    void replaceResourceGrantsPersistsAcrossMultipleBatchesAndReplacesExisting() throws Exception {
        AccessPostgresTestSupport.withIsolatedSchema("it_access_batch", ctx -> {
            int batchCount = 225;
            List<VisibilityGrantInput> batchInputs = new ArrayList<>(batchCount);
            for (int i = 0; i < batchCount; i++) {
                batchInputs.add(new VisibilityGrantInput(
                        GrantTargetType.DEPARTMENT,
                        String.format("dept_%03d", i),
                        i % 2 == 0));
            }

            List<VisibilityGrant> saved = ctx.accessPolicyService().replaceResourceGrants(
                    ResourceType.KNOWLEDGE_BASE, "kb_batch_1", batchInputs);
            assertThat(saved).hasSize(batchCount);

            List<VisibilityGrant> persisted = ctx.accessPolicyService().listGrants(
                    ResourceType.KNOWLEDGE_BASE, "kb_batch_1");
            assertThat(persisted).hasSize(batchCount);
            assertThat(persisted.get(0).targetId()).isEqualTo("dept_000");
            assertThat(persisted.get(0).includeSubdepartments()).isTrue();
            assertThat(persisted.get(batchCount - 1).targetId()).isEqualTo("dept_224");
            assertThat(persisted.get(batchCount - 1).includeSubdepartments()).isTrue();

            List<VisibilityGrantInput> replacement = List.of(
                    new VisibilityGrantInput(GrantTargetType.DEPARTMENT, "dept_a", false),
                    new VisibilityGrantInput(GrantTargetType.DEPARTMENT, "dept_b", true),
                    new VisibilityGrantInput(GrantTargetType.ROLE, "member", false));
            List<VisibilityGrant> replaced = ctx.accessPolicyService().replaceResourceGrants(
                    ResourceType.KNOWLEDGE_BASE, "kb_batch_1", replacement);
            assertThat(replaced).hasSize(3);
            assertThat(ctx.accessPolicyService().listGrants(
                    ResourceType.KNOWLEDGE_BASE, "kb_batch_1")).hasSize(3);

            List<VisibilityGrant> cleared = ctx.accessPolicyService().replaceResourceGrants(
                    ResourceType.KNOWLEDGE_BASE, "kb_batch_1", List.of());
            assertThat(cleared).isEmpty();
            assertThat(ctx.accessPolicyService().listGrants(
                    ResourceType.KNOWLEDGE_BASE, "kb_batch_1")).isEmpty();
        });
    }
}
