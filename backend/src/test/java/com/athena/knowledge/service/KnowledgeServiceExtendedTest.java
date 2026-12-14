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
                                                    .listBases("u1", 0, 10, null, null))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("invalid_pagination");

                    KnowledgeBaseListResponse list =
                            ctx.knowledgeService().listBases("u1", 1, 10, "department", "dept_1");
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
                        "{\"name\":\"srv\",\"transport\":\"stdio\",\"command\":\"/bin/echo\","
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
}
