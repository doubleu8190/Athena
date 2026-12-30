package com.athena.knowledge.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.access.enums.GrantTargetType;
import com.athena.access.enums.VisibilityScope;
import com.athena.config.JacksonConfig;
import com.athena.knowledge.KnowledgeIntegrationTestSupport;
import com.athena.knowledge.model.KnowledgeModels;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseListResponse;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBasePatchRequest;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseRequest;
import com.athena.knowledge.model.KnowledgeModels.KnowledgeBaseResponse;
import com.athena.knowledge.model.KnowledgeModels.VisibilityGrantRequest;
import com.athena.mcp.model.McpModels.McpServerCreateRequest;
import com.athena.security.enums.UserRole;
import com.athena.web.DomainException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class KnowledgeServiceExtendedTest {

    @Test
    void createListGetUpdateAndDeleteBase() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPg(
                "kb_svc_ext_crud",
                ctx -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "u1", UserRole.SUPER_ADMIN, ctx.clock().instant());
                    KnowledgeIntegrationTestSupport.seedDepartment(
                            ctx.jdbc(), "dept_1", "Engineering", ctx.clock().instant());
                    KnowledgeIntegrationTestSupport.seedUserDepartment(
                            ctx.jdbc(), "u1", "dept_1", true);

                    KnowledgeBaseRequest req =
                            new KnowledgeBaseRequest(
                                    "Engineering Docs",
                                    "Internal wiki",
                                    VisibilityScope.DEPARTMENT,
                                    "dept_1",
                                    List.of(
                                            new VisibilityGrantRequest(
                                                    GrantTargetType.DEPARTMENT, "dept_1", true)));
                    KnowledgeBaseResponse created = ctx.knowledgeService().createBase("u1", req);
                    assertThat(created.name()).isEqualTo("Engineering Docs");
                    assertThat(created.visibilityScope()).isEqualTo(VisibilityScope.DEPARTMENT);
                    assertThat(created.ownerDepartmentId()).isEqualTo("dept_1");

                    // listBases pagination validation & filter
                    assertThatThrownBy(
                                    () ->
                                            ctx.knowledgeService()
                                                    .listBases("u1", 0, 10, null, null, false))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("invalid_pagination");

                    KnowledgeBaseListResponse list =
                            ctx.knowledgeService().listBases("u1", 1, 10, "department", "dept_1", false);
                    assertThat(list.items()).hasSize(1);
                    assertThat(list.items().get(0).id()).isEqualTo(created.id());

                    // getBase
                    assertThat(ctx.knowledgeService().getBase("u1", created.id()).id())
                            .isEqualTo(created.id());

                    // updateBase: empty patch & null scope validation
                    KnowledgeBasePatchRequest emptyPatch = new KnowledgeBasePatchRequest();
                    assertThatThrownBy(
                                    () ->
                                            ctx.knowledgeService()
                                                    .updateBase("u1", created.id(), emptyPatch))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("knowledge_base_patch_empty");

                    KnowledgeBasePatchRequest nullScopePatch = new KnowledgeBasePatchRequest();
                    nullScopePatch.setVisibilityScope(null);
                    assertThatThrownBy(
                                    () ->
                                            ctx.knowledgeService()
                                                    .updateBase(
                                                            "u1", created.id(), nullScopePatch))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("visibility_scope_invalid");

                    // updateBase name & description
                    KnowledgeBasePatchRequest namePatch = new KnowledgeBasePatchRequest();
                    namePatch.setName("Updated Name");
                    namePatch.setDescription("Updated Desc");
                    assertThat(
                                    ctx.knowledgeService()
                                            .updateBase("u1", created.id(), namePatch)
                                            .name())
                            .isEqualTo("Updated Name");

                    // updateBase visibility patch -> COMPANY clears ownerDepartmentId in PG
                    KnowledgeBasePatchRequest visPatch = new KnowledgeBasePatchRequest();
                    visPatch.setVisibilityScope(VisibilityScope.COMPANY);
                    visPatch.setOwnerDepartmentId(null);
                    visPatch.setVisibilityGrants(List.of());
                    KnowledgeBaseResponse updatedVis =
                            ctx.knowledgeService().updateBase("u1", created.id(), visPatch);
                    assertThat(updatedVis.visibilityScope()).isEqualTo(VisibilityScope.COMPANY);
                    assertThat(updatedVis.ownerDepartmentId()).isNull();

                    // deleteBase soft-deletes & enqueues cleanup job
                    ctx.knowledgeService().deleteBase("u1", created.id());
                    assertThat(
                                    ctx.jdbc()
                                            .queryForObject(
                                                    "SELECT deleted_at IS NOT NULL FROM"
                                                            + " knowledge_bases WHERE id = ?",
                                                    Boolean.class,
                                                    created.id()))
                            .isTrue();
                    assertThat(
                                    ctx.jdbc()
                                            .queryForObject(
                                                    "SELECT count(*) FROM knowledge_jobs WHERE"
                                                            + " kind = 'cleanup' AND target_id = ?",
                                                    Integer.class,
                                                    created.id()))
                            .isEqualTo(1);
                });
    }

    @Test
    void projectBindings_andFilterReadableBaseIds() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPg(
                "kb_svc_ext_bind",
                ctx -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "u1", UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeIntegrationTestSupport.seedProject(
                            ctx.jdbc(), "proj_1", "u1", "P1", ctx.clock().instant());
                    KnowledgeBaseResponse kb1 =
                            ctx.knowledgeService()
                                    .createBase(
                                            "u1",
                                            new KnowledgeBaseRequest(
                                                    "KB1",
                                                    null,
                                                    VisibilityScope.PERSONAL,
                                                    null,
                                                    null));

                    // bind & idempotent re-bind
                    ctx.knowledgeService().bindProjectBase("u1", "proj_1", kb1.id());
                    ctx.knowledgeService().bindProjectBase("u1", "proj_1", kb1.id());
                    assertThat(ctx.knowledgeService().listProjectBases("u1", "proj_1")).hasSize(1);

                    // filterReadableBaseIds
                    Set<String> ids =
                            ctx.knowledgeService().filterReadableBaseIds("u1", List.of(kb1.id()));
                    assertThat(ids).containsExactly(kb1.id());
                    assertThat(ctx.knowledgeService().filterReadableBaseIds("u1", List.of()))
                            .isEmpty();

                    // unbind
                    ctx.knowledgeService().unbindProjectBase("u1", "proj_1", kb1.id());
                    assertThat(ctx.knowledgeService().listProjectBases("u1", "proj_1")).isEmpty();

                    // Fill up to MAX_PROJECT_KNOWLEDGE_BASES and verify next bind throws 409
                    for (int i = 0; i < KnowledgeModels.MAX_PROJECT_KNOWLEDGE_BASES; i++) {
                        KnowledgeBaseResponse extra =
                                ctx.knowledgeService()
                                        .createBase(
                                                "u1",
                                                new KnowledgeBaseRequest(
                                                        "KB_extra_" + i,
                                                        null,
                                                        VisibilityScope.PERSONAL,
                                                        null,
                                                        null));
                        ctx.knowledgeService().bindProjectBase("u1", "proj_1", extra.id());
                    }
                    assertThatThrownBy(
                                    () ->
                                            ctx.knowledgeService()
                                                    .bindProjectBase("u1", "proj_1", kb1.id()))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("project_knowledge_limit_reached")
                            .extracting(e -> ((DomainException) e).getStatus())
                            .isEqualTo(HttpStatus.CONFLICT);
                });
    }

    @Test
    void blankVisibilityScopeAppliesCreateDefaultAndRejectsPatch() throws Exception {
        ObjectMapper mapper =
                JacksonConfig.sharedJsonMapper()
                        .copy()
                        .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);

        KnowledgeBaseRequest kbReq =
                mapper.readValue(
                        """
                        {"name":"My KB","visibility_scope":""}
                        """,
                        KnowledgeBaseRequest.class);
        assertThat(kbReq.visibilityScope()).isNull();
        assertThat(kbReq.resolvedScope()).isEqualTo(VisibilityScope.PERSONAL);

        KnowledgeBaseRequest fullWidthSpaceKbReq =
                mapper.readValue(
                        "{\"name\":\"My KB\",\"visibility_scope\":\"\u3000\"}",
                        KnowledgeBaseRequest.class);
        assertThat(fullWidthSpaceKbReq.visibilityScope()).isNull();
        assertThat(fullWidthSpaceKbReq.resolvedScope()).isEqualTo(VisibilityScope.PERSONAL);

        McpServerCreateRequest mcpReq =
                mapper.readValue(
                        "{\"name\":\"srv\",\"transport\":\"streamable_http\",\"url\":\"https://example.com/mcp\","
                                + "\"visibility_scope\":\"\u3000\"}",
                        McpServerCreateRequest.class);
        assertThat(mcpReq.visibilityScope()).isNull();
        assertThat(mcpReq.parsedVisibilityScope()).isEqualTo(VisibilityScope.COMPANY);

        KnowledgeBasePatchRequest patchReq =
                mapper.readValue(
                        """
                        {"visibility_scope":""}
                        """,
                        KnowledgeBasePatchRequest.class);
        assertThat(patchReq.isVisibilityScopeSet()).isTrue();
        assertThat(patchReq.getVisibilityScope()).isNull();

        KnowledgeIntegrationTestSupport.withIsolatedPg(
                "kb_svc_ext_blank",
                ctx -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "u1", UserRole.MEMBER, ctx.clock().instant());
                    KnowledgeBaseResponse created =
                            ctx.knowledgeService().createBase("u1", kbReq);
                    assertThatThrownBy(
                                    () ->
                                            ctx.knowledgeService()
                                                    .updateBase("u1", created.id(), patchReq))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("visibility_scope_invalid");
                });
    }

    @Test
    void listBasesAppliesReadableScopePredicateAndDatabasePagination() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPg(
                "kb_svc_ext_visibility",
                ctx -> {
                    Instant now = ctx.clock().instant();
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "u_super", UserRole.SUPER_ADMIN, now);
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "u_deptadmin", UserRole.DEPT_ADMIN, now);
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "u_member", UserRole.MEMBER, now);
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "u_other", UserRole.MEMBER, now);
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "u_disabled", UserRole.MEMBER, now);
                    ctx.jdbc().update(
                            "UPDATE users SET status = 'disabled' WHERE id = 'u_disabled'");

                    KnowledgeIntegrationTestSupport.seedDepartment(
                            ctx.jdbc(), "dept_a", "Department A", now);
                    KnowledgeIntegrationTestSupport.seedDepartment(
                            ctx.jdbc(), "dept_child", "Department A Child", now);
                    ctx.jdbc().update(
                            "UPDATE departments SET parent_id = 'dept_a', path = ? WHERE id = ?",
                            "/dept_a/dept_child/",
                            "dept_child");
                    KnowledgeIntegrationTestSupport.seedDepartment(
                            ctx.jdbc(), "dept_b", "Department B", now);
                    KnowledgeIntegrationTestSupport.seedUserDepartment(
                            ctx.jdbc(), "u_member", "dept_child", true);
                    KnowledgeIntegrationTestSupport.seedDeptAdminScope(
                            ctx.jdbc(), "u_deptadmin", "dept_a", now);

                    String company =
                            createBase(ctx, "u_super", "company", VisibilityScope.COMPANY, null, null)
                                    .id();
                    createBase(
                            ctx,
                            "u_member",
                            "personal_member",
                            VisibilityScope.PERSONAL,
                            null,
                            null);
                    createBase(
                            ctx,
                            "u_other",
                            "personal_other",
                            VisibilityScope.PERSONAL,
                            null,
                            null);
                    createBase(
                            ctx,
                            "u_super",
                            "dept_child_grant",
                            VisibilityScope.DEPARTMENT,
                            "dept_child",
                            List.of(
                                    new VisibilityGrantRequest(
                                            GrantTargetType.DEPARTMENT, "dept_child", true)));
                    createBase(
                            ctx,
                            "u_super",
                            "dept_child_direct_grant",
                            VisibilityScope.DEPARTMENT,
                            "dept_child",
                            List.of(
                                    new VisibilityGrantRequest(
                                            GrantTargetType.DEPARTMENT, "dept_child", false)));
                    createBase(
                            ctx,
                            "u_super",
                            "dept_a_sub_grant",
                            VisibilityScope.DEPARTMENT,
                            "dept_a",
                            List.of(
                                    new VisibilityGrantRequest(
                                            GrantTargetType.DEPARTMENT, "dept_a", true)));
                    createBase(
                            ctx,
                            "u_super",
                            "dept_a_direct_grant",
                            VisibilityScope.DEPARTMENT,
                            "dept_a",
                            List.of(
                                    new VisibilityGrantRequest(
                                            GrantTargetType.DEPARTMENT, "dept_a", false)));
                    createBase(
                            ctx,
                            "u_super",
                            "dept_a_no_grant",
                            VisibilityScope.DEPARTMENT,
                            "dept_a",
                            List.of());
                    createBase(
                            ctx,
                            "u_super",
                            "dept_b_role_grant",
                            VisibilityScope.DEPARTMENT,
                            "dept_b",
                            List.of(
                                    new VisibilityGrantRequest(
                                            GrantTargetType.ROLE,
                                            UserRole.MEMBER.value(),
                                            false)));
                    createBase(
                            ctx,
                            "u_super",
                            "dept_b_no_grant",
                            VisibilityScope.DEPARTMENT,
                            "dept_b",
                            List.of());

                    record OrderedBase(String name, int ageSeconds) {
                    }
                    List<OrderedBase> orderedBases =
                            List.of(
                                    new OrderedBase("dept_b_no_grant", 90),
                                    new OrderedBase("dept_b_role_grant", 80),
                                    new OrderedBase("dept_a_no_grant", 70),
                                    new OrderedBase("dept_a_direct_grant", 60),
                                    new OrderedBase("dept_a_sub_grant", 50),
                                    new OrderedBase("dept_child_direct_grant", 45),
                                    new OrderedBase("dept_child_grant", 40),
                                    new OrderedBase("personal_other", 30),
                                    new OrderedBase("personal_member", 20),
                                    new OrderedBase("company", 10));
                    for (OrderedBase base : orderedBases) {
                        ctx.jdbc().update(
                                "UPDATE knowledge_bases SET updated_at = ? WHERE name = ?",
                                Timestamp.from(now.minusSeconds(base.ageSeconds())),
                                base.name());
                    }
                    assertThat(company).isNotBlank();

                    List<String> memberNames = new ArrayList<>();
                    String[][] memberPages = {
                        {"company", "personal_member"},
                        {"dept_child_grant", "dept_child_direct_grant"},
                        {"dept_a_sub_grant", "dept_b_role_grant"},
                        {}
                    };
                    for (int page = 1; page <= memberPages.length; page++) {
                        List<String> pageNames =
                                ctx.knowledgeService()
                                        .listBases("u_member", page, 2, null, null, false)
                                        .items()
                                        .stream()
                                        .map(KnowledgeBaseResponse::name)
                                        .toList();
                        assertThat(pageNames).containsExactly(memberPages[page - 1]);
                        memberNames.addAll(pageNames);
                    }
                    assertThat(memberNames)
                            .containsExactly(
                                    "company",
                                    "personal_member",
                                    "dept_child_grant",
                                    "dept_child_direct_grant",
                                    "dept_a_sub_grant",
                                    "dept_b_role_grant");

                    assertThat(
                                    ctx.knowledgeService()
                                            .listBases("u_member", 1, 20, "department", null, false)
                                            .items()
                                            .stream()
                                            .map(KnowledgeBaseResponse::name)
                                            .toList())
                            .containsExactly(
                                    "dept_child_grant",
                                    "dept_child_direct_grant",
                                    "dept_a_sub_grant",
                                    "dept_b_role_grant");
                    assertThat(
                                    ctx.knowledgeService()
                                            .listBases("u_member", 1, 20, null, "dept_a", false)
                                            .items()
                                            .stream()
                                            .map(KnowledgeBaseResponse::name)
                                            .toList())
                            .containsExactly("dept_a_sub_grant");
                    assertThat(
                                    ctx.knowledgeService()
                                            .listBases("u_deptadmin", 1, 20, null, null, false)
                                            .items()
                                            .stream()
                                            .map(KnowledgeBaseResponse::name)
                                            .toList())
                            .containsExactly(
                                    "company",
                                    "dept_child_grant",
                                    "dept_child_direct_grant",
                                    "dept_a_sub_grant",
                                    "dept_a_direct_grant",
                                    "dept_a_no_grant");
                    assertThat(
                                    ctx.knowledgeService()
                                            .listBases("u_other", 1, 20, null, null, false)
                                            .items()
                                            .stream()
                                            .map(KnowledgeBaseResponse::name)
                                            .toList())
                            .containsExactly("company", "personal_other", "dept_b_role_grant");
                    assertThat(
                                    ctx.knowledgeService()
                                            .listBases("u_super", 1, 20, null, null, false)
                                            .items())
                            .hasSize(8)
                            .extracting(KnowledgeBaseResponse::name)
                            .containsExactly(
                                    "company",
                                    "dept_child_grant",
                                    "dept_child_direct_grant",
                                    "dept_a_sub_grant",
                                    "dept_a_direct_grant",
                                    "dept_a_no_grant",
                                    "dept_b_role_grant",
                                    "dept_b_no_grant");
                    assertThat(
                                    ctx.knowledgeService()
                                            .listBases("u_disabled", 1, 20, null, null, false)
                                            .items())
                            .isEmpty();
                    assertThat(
                                    ctx.knowledgeService()
                                            .listBases("u_missing", 1, 20, null, null, false)
                                            .items())
                            .isEmpty();
                });
    }

    @Test
    void restrictedKnowledgeBaseSeparatesRuntimeAndManageableViews() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPg(
                "kb_restricted_views",
                ctx -> {
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(),
                            "u_super",
                            UserRole.SUPER_ADMIN,
                            KnowledgeIntegrationTestSupport.DEFAULT_NOW);
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(),
                            "u_e2e",
                            UserRole.MEMBER,
                            KnowledgeIntegrationTestSupport.DEFAULT_NOW);
                    KnowledgeIntegrationTestSupport.seedUser(
                            ctx.jdbc(),
                            "u_other",
                            UserRole.MEMBER,
                            KnowledgeIntegrationTestSupport.DEFAULT_NOW);

                    KnowledgeBaseResponse restricted =
                            createBase(
                                    ctx,
                                    "u_super",
                                    "restricted_e2e_kb",
                                    VisibilityScope.RESTRICTED,
                                    null,
                                    List.of(
                                            new VisibilityGrantRequest(
                                                    GrantTargetType.USER, "u_e2e", false)));
                    assertThat(restricted.visibilityScope()).isEqualTo(VisibilityScope.RESTRICTED);
                    assertThat(restricted.ownerDepartmentId()).isNull();

                    // T-27: include_manageable=false（运行视图）严格隔离未授权超管
                    assertThat(
                                    ctx.knowledgeService()
                                            .listBases("u_e2e", 1, 20, null, null, false)
                                            .items())
                            .extracting(KnowledgeBaseResponse::id)
                            .containsExactly(restricted.id());
                    assertThat(
                                    ctx.knowledgeService()
                                            .listBases("u_super", 1, 20, null, null, false)
                                            .items())
                            .isEmpty();
                    assertThat(
                                    ctx.knowledgeService()
                                            .listBases("u_super", 1, 20, null, null, true)
                                            .items())
                            .extracting(KnowledgeBaseResponse::id)
                            .containsExactly(restricted.id());
                    assertThat(
                                    ctx.knowledgeService()
                                            .listBases("u_other", 1, 20, null, null, true)
                                            .items())
                            .isEmpty();

                    // T-29: getBase 对管理端超管放行，对未授权普通成员返回 404
                    assertThat(ctx.knowledgeService().getBase("u_super", restricted.id()).id())
                            .isEqualTo(restricted.id());
                    assertThatThrownBy(
                                    () -> ctx.knowledgeService().getBase("u_other", restricted.id()))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("knowledge_base_not_found");
                });
    }

    private static KnowledgeBaseResponse createBase(
            KnowledgeIntegrationTestSupport.KnowledgeContext ctx,
            String ownerId,
            String name,
            VisibilityScope scope,
            String ownerDepartmentId,
            List<VisibilityGrantRequest> grants) {
        return ctx.knowledgeService()
                .createBase(
                        ownerId,
                        new KnowledgeBaseRequest(
                                name, null, scope, ownerDepartmentId, grants));
    }
}
