package com.athena.subagent.service;

import static com.athena.subagent.SubagentPostgresTestSupport.DEFAULT_NOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.access.enums.GrantTargetType;
import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.access.model.AccessModels.VisibilityGrantRequestDto;
import com.athena.common.BuiltinToolIds;
import com.athena.common.PatchField;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.subagent.SubagentPostgresTestSupport;
import com.athena.subagent.entity.SubagentEntity;
import com.athena.subagent.enums.SubagentExecutionMode;
import com.athena.subagent.model.SubagentModels.SubagentCreateRequest;
import com.athena.subagent.model.SubagentModels.SubagentEnabledRequest;
import com.athena.subagent.model.SubagentModels.SubagentListResponse;
import com.athena.subagent.model.SubagentModels.SubagentResponse;
import com.athena.subagent.model.SubagentModels.SubagentUpdateRequest;
import com.athena.web.DomainException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class SubagentServiceExtendedTest {

    @Test
    void validationHelpers_rejectInvalidValuesOffline() {
        assertThatThrownBy(() -> SubagentService.validateSlug(null))
                .isInstanceOf(DomainException.class)
                .hasMessage("subagent_slug_invalid");
        assertThatThrownBy(() -> SubagentService.validateSlug("BAD SLUG"))
                .isInstanceOf(DomainException.class)
                .hasMessage("subagent_slug_invalid");
        assertThatThrownBy(() -> SubagentService.validateName("  "))
                .isInstanceOf(DomainException.class)
                .hasMessage("subagent_name_invalid");
        assertThatThrownBy(() -> SubagentService.validateDescription("bad\u0000desc"))
                .isInstanceOf(DomainException.class)
                .hasMessage("subagent_description_invalid");
        assertThatThrownBy(() -> SubagentService.validateSystemPrompt(""))
                .isInstanceOf(DomainException.class)
                .hasMessage("subagent_system_prompt_invalid");
        assertThatThrownBy(() -> SubagentService.validateMaxLlmRequests(0))
                .isInstanceOf(DomainException.class)
                .hasMessage("subagent_max_llm_requests_invalid");
        assertThatThrownBy(() -> SubagentService.validateTimeoutSeconds(1))
                .isInstanceOf(DomainException.class)
                .hasMessage("subagent_timeout_seconds_invalid");
    }

    @Test
    void listSubagents_andListEnabledForUser_enforceVisibilityAndRoleBoundaries() throws Exception {
        SubagentPostgresTestSupport.withIsolatedSchema(
                "subagent_vis",
                ctx -> {
                    SubagentPostgresTestSupport.seedUser(
                            ctx.jdbc(), "u_admin", "a@b.com", UserRole.SUPER_ADMIN, DEFAULT_NOW);
                    SubagentPostgresTestSupport.seedUser(
                            ctx.jdbc(), "u_dept", "d@b.com", UserRole.DEPT_ADMIN, DEFAULT_NOW);
                    SubagentPostgresTestSupport.seedUser(
                            ctx.jdbc(), "u_mem", "m@b.com", UserRole.MEMBER, DEFAULT_NOW);
                    SubagentPostgresTestSupport.seedDepartment(
                            ctx.jdbc(), "dept_1", "ext_1", "研发部", "/dept_1/", DEFAULT_NOW);
                    SubagentPostgresTestSupport.seedDepartment(
                            ctx.jdbc(), "dept_2", "ext_2", "财务部", "/dept_2/", DEFAULT_NOW);
                    SubagentPostgresTestSupport.seedUserDepartment(
                            ctx.jdbc(), "u_dept", "dept_1", true);
                    SubagentPostgresTestSupport.seedUserDepartment(
                            ctx.jdbc(), "u_mem", "dept_1", true);
                    SubagentPostgresTestSupport.seedDeptAdminScope(
                            ctx.jdbc(), "u_dept", "dept_1", true, "u_admin", DEFAULT_NOW);

                    AuthContext adminActor =
                            SubagentPostgresTestSupport.authContext(
                                    "u_admin", "a@b.com", UserRole.SUPER_ADMIN);
                    AuthContext deptActor =
                            SubagentPostgresTestSupport.authContext(
                                    "u_dept", "d@b.com", UserRole.DEPT_ADMIN);
                    AuthContext memberActor =
                            SubagentPostgresTestSupport.authContext(
                                    "u_mem", "m@b.com", UserRole.MEMBER);

                    assertThatThrownBy(
                                    () ->
                                            ctx.subagentService()
                                                    .listSubagents(memberActor, 0, 10, null))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("admin_required");

                    ctx.subagentService()
                            .createSubagent(
                                    adminActor,
                                    new SubagentCreateRequest(
                                            "company-agent",
                                            "Company Agent",
                                            "Company wide",
                                            "Be helpful.",
                                            null,
                                            List.of(BuiltinToolIds.MEMORY_SEARCH_TOOL_ID),
                                            true,
                                            null,
                                            null,
                                            VisibilityScope.COMPANY,
                                            null,
                                            null,
                                            SubagentExecutionMode.REACT,
                                            null,
                                            null));
                    SubagentCreateRequest deptOneReq =
                            new SubagentCreateRequest(
                                    "dept-one-agent",
                                    "Dept 1 Agent",
                                    "Dept 1 only",
                                    "Help dept 1.",
                                    null,
                                    List.of(),
                                    true,
                                    null,
                                    null,
                                    VisibilityScope.DEPARTMENT,
                                    "dept_1",
                                    List.of(
                                            new VisibilityGrantRequestDto(
                                                    GrantTargetType.DEPARTMENT,
                                                    "dept_1",
                                                    true)),
                                    SubagentExecutionMode.REACT,
                                    null,
                                    null);
                    // SUBAGENT is not dept_admin manageable -> 403 permission_denied
                    assertThatThrownBy(
                                    () -> ctx.subagentService().createSubagent(deptActor, deptOneReq))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("permission_denied");

                    ctx.subagentService().createSubagent(adminActor, deptOneReq);
                    ctx.subagentService()
                            .createSubagent(
                                    adminActor,
                                    new SubagentCreateRequest(
                                            "dept-two-agent",
                                            "Dept 2 Agent",
                                            "Dept 2 only",
                                            "Help dept 2.",
                                            null,
                                            List.of(),
                                            true,
                                            null,
                                            null,
                                            VisibilityScope.DEPARTMENT,
                                            "dept_2",
                                            List.of(
                                                    new VisibilityGrantRequestDto(
                                                            GrantTargetType.DEPARTMENT,
                                                            "dept_2",
                                                            true)),
                                            SubagentExecutionMode.REACT,
                                            null,
                                            null));

                    SubagentListResponse adminList =
                            ctx.subagentService().listSubagents(adminActor, 0, 10, true);
                    assertThat(adminList.total()).isEqualTo(3);

                    SubagentListResponse deptList =
                            ctx.subagentService().listSubagents(deptActor, 0, 10, true);
                    assertThat(deptList.total()).isEqualTo(0);

                    List<SubagentEntity> memberReadable =
                            ctx.subagentService().listEnabledSubagentsForUser("u_mem");
                    assertThat(memberReadable)
                            .extracting(SubagentEntity::getSlug)
                            .containsExactly("company-agent", "dept-one-agent");
                });
    }

    @Test
    void createUpdateEnableAndDeleteSubagent_fullLifecycleWithPostgres() throws Exception {
        SubagentPostgresTestSupport.withIsolatedSchema(
                "subagent_lifecycle",
                ctx -> {
                    SubagentPostgresTestSupport.seedUser(
                            ctx.jdbc(), "u_admin", "a@b.com", UserRole.SUPER_ADMIN, DEFAULT_NOW);
                    SubagentPostgresTestSupport.seedDepartment(
                            ctx.jdbc(), "dept_1", "ext_1", "研发部", "/dept_1/", DEFAULT_NOW);
                    SubagentPostgresTestSupport.seedModelProfile(
                            ctx.jdbc(), "prof_1", "GPT-4o", DEFAULT_NOW);
                    SubagentPostgresTestSupport.seedMcpServer(
                            ctx.jdbc(),
                            "srv_1",
                            "HR MCP",
                            true,
                            VisibilityScope.COMPANY,
                            null,
                            DEFAULT_NOW);
                    SubagentPostgresTestSupport.seedMcpTool(
                            ctx.jdbc(),
                            "tool_mcp_1",
                            "srv_1",
                            "hr_lookup",
                            "Lookup HR",
                            true,
                            DEFAULT_NOW);

                    AuthContext adminActor =
                            SubagentPostgresTestSupport.authContext(
                                    "u_admin", "a@b.com", UserRole.SUPER_ADMIN);

                    // Non-existent model profile -> 404
                    assertThatThrownBy(
                                    () ->
                                            ctx.subagentService()
                                                    .createSubagent(
                                                            adminActor,
                                                            new SubagentCreateRequest(
                                                                    "bad-profile",
                                                                    "Bad",
                                                                    "Desc",
                                                                    "Prompt",
                                                                    "prof_missing",
                                                                    List.of(),
                                                                    true,
                                                                    null,
                                                                    null,
                                                                    VisibilityScope.COMPANY,
                                                                    null,
                                                                    null,
                                                                    SubagentExecutionMode.REACT,
                                                                    null,
                                                                    null)))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("model_profile_not_found");

                    // Non-existent MCP tool -> 422
                    assertThatThrownBy(
                                    () ->
                                            ctx.subagentService()
                                                    .createSubagent(
                                                            adminActor,
                                                            new SubagentCreateRequest(
                                                                    "bad-tool",
                                                                    "Bad",
                                                                    "Desc",
                                                                    "Prompt",
                                                                    null,
                                                                    List.of("tool_missing"),
                                                                    true,
                                                                    null,
                                                                    null,
                                                                    VisibilityScope.COMPANY,
                                                                    null,
                                                                    null,
                                                                    SubagentExecutionMode.REACT,
                                                                    null,
                                                                    null)))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("subagent_allowed_tools_invalid");

                    // Create department-scoped subagent with grants, model profile, and MCP tool
                    SubagentResponse created =
                            ctx.subagentService()
                                    .createSubagent(
                                            adminActor,
                                            new SubagentCreateRequest(
                                                    "research-agent",
                                                    "Research Agent",
                                                    "Does research",
                                                    "You are a researcher.",
                                                    "prof_1",
                                                    List.of(
                                                            BuiltinToolIds.MEMORY_SEARCH_TOOL_ID,
                                                            "tool_mcp_1"),
                                                    true,
                                                    10,
                                                    60,
                                                    VisibilityScope.DEPARTMENT,
                                                    "dept_1",
                                                    List.of(
                                                            new VisibilityGrantRequestDto(
                                                                    GrantTargetType.DEPARTMENT,
                                                                    "dept_1",
                                                                    true)),
                                                    SubagentExecutionMode.REACT,
                                                    null,
                                                    null));
                    assertThat(created.slug()).isEqualTo("research-agent");
                    assertThat(created.visibilityGrants()).hasSize(1);
                    assertThat(
                                    ctx.accessPolicyService()
                                            .listGrants(ResourceType.SUBAGENT, created.id()))
                            .hasSize(1);

                    // getSubagent
                    SubagentResponse fetched =
                            ctx.subagentService().getSubagent(adminActor, created.id());
                    assertThat(fetched.id()).isEqualTo(created.id());
                    assertThat(fetched.modelProfileId()).isEqualTo("prof_1");

                    // updateSubagent: invalid version -> 422
                    assertThatThrownBy(
                                    () ->
                                            ctx.subagentService()
                                                    .updateSubagent(
                                                            adminActor,
                                                            created.id(),
                                                            new SubagentUpdateRequest(
                                                                    0,
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    null,
                                                                    PatchField.absent(),
                                                                    PatchField.absent())))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("subagent_version_invalid");

                    // updateSubagent: switch to company scope deletes grants & clears modelProfile
                    SubagentResponse updated =
                            ctx.subagentService()
                                    .updateSubagent(
                                            adminActor,
                                            created.id(),
                                            new SubagentUpdateRequest(
                                                    1,
                                                    "research-v2",
                                                    "New Name",
                                                    "New Desc",
                                                    "New Prompt",
                                                    "",
                                                    List.of(),
                                                    8,
                                                    90,
                                                    VisibilityScope.COMPANY,
                                                    null,
                                                    null,
                                                    null,
                                                    PatchField.absent(),
                                                    PatchField.absent()));
                    assertThat(updated.slug()).isEqualTo("research-v2");
                    assertThat(updated.version()).isEqualTo(2);
                    assertThat(updated.modelProfileId()).isNull();
                    assertThat(updated.ownerDepartmentId()).isNull();
                    assertThat(updated.visibilityGrants()).isEmpty();
                    assertThat(
                                    ctx.accessPolicyService()
                                            .listGrants(ResourceType.SUBAGENT, created.id()))
                            .isEmpty();

                    // Re-read from PostgreSQL to verify NULL persistence for cleared fields
                    SubagentEntity reloaded = ctx.subagentMapper().selectById(created.id());
                    assertThat(reloaded.getModelProfileId()).isNull();
                    assertThat(reloaded.getOwnerDepartmentId()).isNull();
                    assertThat(reloaded.getVisibilityScope()).isEqualTo(VisibilityScope.COMPANY);
                    assertThat(reloaded.getVersion()).isEqualTo(2);
                    assertThat(
                                    ctx.subagentService()
                                            .getSubagent(adminActor, created.id())
                                            .modelProfileId())
                            .isNull();

                    // setSubagentEnabled
                    SubagentResponse disabled =
                            ctx.subagentService()
                                    .setSubagentEnabled(
                                            adminActor,
                                            created.id(),
                                            new SubagentEnabledRequest(false));
                    assertThat(disabled.enabled()).isFalse();
                    assertThat(disabled.version()).isEqualTo(3);

                    // deleteSubagent + idempotent second call
                    ctx.subagentService().deleteSubagent(adminActor, created.id());
                    SubagentEntity deletedRow = ctx.subagentMapper().selectById(created.id());
                    assertThat(deletedRow.getDeletedAt()).isNotNull();
                    assertThat(deletedRow.getEnabled()).isFalse();

                    ctx.subagentService().deleteSubagent(adminActor, created.id());

                    // Deleted subagent returns 404 on getSubagent
                    assertThatThrownBy(
                                    () ->
                                            ctx.subagentService()
                                                    .getSubagent(adminActor, created.id()))
                            .isInstanceOf(DomainException.class)
                            .extracting(e -> ((DomainException) e).getStatus())
                            .isEqualTo(HttpStatus.NOT_FOUND);

                    // Soft-deleted slug can be reused via partial unique index
                    SubagentResponse recreated =
                            ctx.subagentService()
                                    .createSubagent(
                                            adminActor,
                                            new SubagentCreateRequest(
                                                    "research-v2",
                                                    "Recreated",
                                                    "Recreated desc",
                                                    "Prompt",
                                                    null,
                                                    List.of(),
                                                    true,
                                                    null,
                                                    null,
                                                    VisibilityScope.COMPANY,
                                                    null,
                                                    null,
                                                    SubagentExecutionMode.REACT,
                                                    null,
                                                    null));
                    assertThat(recreated.id()).isNotEqualTo(created.id());
                });
    }
}
