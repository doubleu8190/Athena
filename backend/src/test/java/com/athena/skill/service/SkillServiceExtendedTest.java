package com.athena.skill.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.access.enums.GrantTargetType;
import com.athena.access.enums.VisibilityScope;
import com.athena.security.enums.UserRole;
import com.athena.security.model.AuthContext;
import com.athena.skill.SkillIntegrationTestSupport;
import com.athena.skill.entity.SkillEntity;
import com.athena.skill.entity.SkillVersionEntity;
import com.athena.skill.enums.SkillExecutionStatus;
import com.athena.skill.model.SkillModels.AdminSkillMarkdownCreateRequest;
import com.athena.skill.model.SkillModels.AdminSkillMarkdownVersionRequest;
import com.athena.skill.model.SkillModels.SkillAdminDetailsResponse;
import com.athena.skill.model.SkillModels.SkillConfigurationRequest;
import com.athena.skill.model.SkillModels.SkillExecutionResponse;
import com.athena.skill.model.SkillModels.SkillListResponse;
import com.athena.skill.model.SkillModels.SkillPersonalCreateRequest;
import com.athena.skill.model.SkillModels.SkillPersonalToggleRequest;
import com.athena.skill.model.SkillModels.SkillPersonalVersionRequest;
import com.athena.skill.model.SkillModels.SkillVersionListResponse;
import com.athena.access.model.AccessModels.VisibilityGrantRequestDto;
import com.athena.web.DomainException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SkillServiceExtendedTest {

    @TempDir Path tempDir;

    @Test
    void listEnabledSkillsForUserAppliesReadableScopePredicate() throws Exception {
        SkillIntegrationTestSupport.withIsolatedPgAndMinio(
                "skill_svc_ext_visibility",
                props -> props.tempRoot(tempDir.toString()),
                ctx -> {
                    Instant now = SkillIntegrationTestSupport.DEFAULT_NOW;
                    AuthContext superAdmin =
                            SkillIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "u_super", UserRole.SUPER_ADMIN, now);
                    AuthContext deptAdmin =
                            SkillIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "u_deptadmin", UserRole.DEPT_ADMIN, now);
                    AuthContext member =
                            SkillIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "u_member", UserRole.MEMBER, now);
                    AuthContext other =
                            SkillIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "u_other", UserRole.MEMBER, now);
                    SkillIntegrationTestSupport.seedUser(
                            ctx.jdbc(), "u_disabled", UserRole.MEMBER, now);
                    ctx.jdbc().update(
                            "UPDATE users SET status = 'disabled' WHERE id = 'u_disabled'");

                    SkillIntegrationTestSupport.seedDepartment(
                            ctx.jdbc(), "dept_a", "Department A", null, now);
                    SkillIntegrationTestSupport.seedDepartment(
                            ctx.jdbc(), "dept_child", "Department A Child", "dept_a", now);
                    SkillIntegrationTestSupport.seedDepartment(
                            ctx.jdbc(), "dept_b", "Department B", null, now);
                    SkillIntegrationTestSupport.seedUserDepartment(
                            ctx.jdbc(), "u_member", "dept_child", true, now);
                    SkillIntegrationTestSupport.seedDeptAdminScope(
                            ctx.jdbc(), "u_deptadmin", "dept_a", true, now);

                    createMarkdownSkill(
                            ctx,
                            superAdmin,
                            "company-skill",
                            VisibilityScope.COMPANY,
                            null,
                            null,
                            true,
                            "vis_company");
                    createMarkdownSkill(
                            ctx,
                            superAdmin,
                            "company-disabled",
                            VisibilityScope.COMPANY,
                            null,
                            null,
                            false,
                            "vis_company_disabled");
                    createMarkdownSkill(
                            ctx,
                            superAdmin,
                            "dept-child-grant",
                            VisibilityScope.DEPARTMENT,
                            "dept_child",
                            List.of(
                                    new VisibilityGrantRequestDto(
                                            GrantTargetType.DEPARTMENT, "dept_child", true)),
                            true,
                            "vis_dept_child_grant");
                    createMarkdownSkill(
                            ctx,
                            superAdmin,
                            "dept-child-direct-grant",
                            VisibilityScope.DEPARTMENT,
                            "dept_child",
                            List.of(
                                    new VisibilityGrantRequestDto(
                                            GrantTargetType.DEPARTMENT, "dept_child", false)),
                            true,
                            "vis_dept_child_direct");
                    createMarkdownSkill(
                            ctx,
                            superAdmin,
                            "dept-a-sub-grant",
                            VisibilityScope.DEPARTMENT,
                            "dept_a",
                            List.of(
                                    new VisibilityGrantRequestDto(
                                            GrantTargetType.DEPARTMENT, "dept_a", true)),
                            true,
                            "vis_dept_a_sub");
                    createMarkdownSkill(
                            ctx,
                            superAdmin,
                            "dept-a-direct-grant",
                            VisibilityScope.DEPARTMENT,
                            "dept_a",
                            List.of(
                                    new VisibilityGrantRequestDto(
                                            GrantTargetType.DEPARTMENT, "dept_a", false)),
                            true,
                            "vis_dept_a_direct");
                    createMarkdownSkill(
                            ctx,
                            superAdmin,
                            "dept-a-no-grant",
                            VisibilityScope.DEPARTMENT,
                            "dept_a",
                            List.of(),
                            true,
                            "vis_dept_a_none");
                    createMarkdownSkill(
                            ctx,
                            superAdmin,
                            "dept-b-role-grant",
                            VisibilityScope.DEPARTMENT,
                            "dept_b",
                            List.of(
                                    new VisibilityGrantRequestDto(
                                            GrantTargetType.ROLE, UserRole.MEMBER.value(), false)),
                            true,
                            "vis_dept_b_role");
                    createMarkdownSkill(
                            ctx,
                            superAdmin,
                            "dept-b-no-grant",
                            VisibilityScope.DEPARTMENT,
                            "dept_b",
                            List.of(),
                            true,
                            "vis_dept_b_none");
                    SkillAdminDetailsResponse deleted =
                            createMarkdownSkill(
                                    ctx,
                                    superAdmin,
                                    "dept-b-deleted",
                                    VisibilityScope.DEPARTMENT,
                                    "dept_b",
                                    List.of(
                                            new VisibilityGrantRequestDto(
                                                    GrantTargetType.DEPARTMENT, "dept_b", true)),
                                    true,
                                    "vis_dept_b_deleted");
                    ctx.skillService().deleteAdminSkill(superAdmin, deleted.id(), 1);

                    SkillAdminDetailsResponse memberPersonal =
                            ctx.personalSkillService()
                                    .createPersonal(
                                            member,
                                            new SkillPersonalCreateRequest(
                                                    "Member Personal", "Desc", "Guide"),
                                            "vis_personal_member");
                    SkillAdminDetailsResponse otherPersonal =
                            ctx.personalSkillService()
                                    .createPersonal(
                                            other,
                                            new SkillPersonalCreateRequest(
                                                    "Other Personal", "Desc", "Guide"),
                                            "vis_personal_other");

                    assertThat(slugs(ctx, "u_member"))
                            .containsExactlyElementsOf(
                                    sorted(
                                            "company-skill",
                                            "dept-a-sub-grant",
                                            "dept-b-role-grant",
                                            "dept-child-direct-grant",
                                            "dept-child-grant",
                                            memberPersonal.slug()));
                    assertThat(slugs(ctx, "u_other"))
                            .containsExactlyElementsOf(
                                    sorted(
                                            "company-skill",
                                            "dept-b-role-grant",
                                            otherPersonal.slug()));
                    assertThat(slugs(ctx, "u_deptadmin"))
                            .containsExactlyElementsOf(
                                    sorted(
                                            "company-skill",
                                            "dept-a-sub-grant",
                                            "dept-a-direct-grant",
                                            "dept-a-no-grant",
                                            "dept-child-direct-grant",
                                            "dept-child-grant"));
                    assertThat(slugs(ctx, "u_super"))
                            .containsExactlyElementsOf(
                                    sorted(
                                            "company-skill",
                                            "dept-a-sub-grant",
                                            "dept-a-direct-grant",
                                            "dept-a-no-grant",
                                            "dept-b-role-grant",
                                            "dept-b-no-grant",
                                            "dept-child-direct-grant",
                                            "dept-child-grant"));
                    assertThat(slugs(ctx, "u_disabled")).isEmpty();
                    assertThat(slugs(ctx, "u_missing")).isEmpty();
                });
    }

    private static SkillAdminDetailsResponse createMarkdownSkill(
            SkillIntegrationTestSupport.SkillTestContext ctx,
            AuthContext admin,
            String slug,
            VisibilityScope scope,
            String ownerDepartmentId,
            List<VisibilityGrantRequestDto> grants,
            boolean enabled,
            String idempotencyKey) {
        return ctx.skillService()
                .createAdminMarkdown(
                        admin,
                        new AdminSkillMarkdownCreateRequest(
                                slug,
                                "Desc",
                                "Guide",
                                scope,
                                ownerDepartmentId,
                                grants,
                                slug,
                                enabled,
                                false,
                                null),
                        idempotencyKey);
    }

    private static List<String> slugs(
            SkillIntegrationTestSupport.SkillTestContext ctx, String userId) {
        return ctx.skillService().listEnabledSkillsForUser(userId).stream()
                .map(SkillEntity::getSlug)
                .toList();
    }

    private static List<String> sorted(String... slugs) {
        List<String> values = new ArrayList<>(List.of(slugs));
        values.sort(Comparator.naturalOrder());
        return values;
    }

    @Test
    void fullAdminPackageMarkdownPersonalAndExecutionLifecycleWithRealPgAndMinio() throws Exception {
        SkillIntegrationTestSupport.withIsolatedPgAndMinio(
                "skill_svc_ext",
                props -> props.tempRoot(tempDir.toString()),
                ctx -> {
                    Instant now = SkillIntegrationTestSupport.DEFAULT_NOW;
                    AuthContext adminActor =
                            SkillIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "u_admin", UserRole.SUPER_ADMIN, now);
                    AuthContext memberActor =
                            SkillIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "u_mem", UserRole.MEMBER, now);
                    SkillIntegrationTestSupport.seedDepartment(
                            ctx.jdbc(), "dept_1", "平台研发部", null, now);
                    SkillIntegrationTestSupport.seedUserDepartment(
                            ctx.jdbc(), "u_mem", "dept_1", true, now);
                    SkillIntegrationTestSupport.seedSessionAndRunToolCall(
                            ctx.jdbc(), "u_admin", "sess_1", "run_1", "call_1", now);

                    // 1. 解析 Markdown 文档
                    byte[] md =
                            "---\nname: My Skill\ndescription: Helpful\n---\n# Guide\nDo X"
                                    .getBytes(StandardCharsets.UTF_8);
                    assertThat(ctx.skillService().parseAdminMarkdown(adminActor, "my.md", md).name())
                            .isEqualTo("My Skill");
                    assertThat(
                                    ctx.personalSkillService()
                                            .parsePersonalDocument("my.md", md)
                                            .name())
                            .isEqualTo("My Skill");
                    assertThatThrownBy(() -> ctx.skillService().listAdmin(memberActor, 1, 100))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("admin_required");

                    // 2. 管理端导入部门级 ZIP 技能包（含可执行脚本）+ 幂等重放 + 冲突拦截
                    String pkgMd =
                            """
                            ---
                            slug: data-skill
                            name: Data Skill
                            description: Desc
                            scripts:
                              - path: scripts/run.sh
                                label: Run
                                purpose: Runs check
                                parameters:
                                  type: object
                            ---
                            # Guide
                            """;
                    byte[] zipV1 =
                            SkillIntegrationTestSupport.buildZip(
                                    Map.of(
                                            "SKILL.md",
                                            pkgMd,
                                            "scripts/run.sh",
                                            "#!/usr/bin/env bash\necho log output\n"));
                    List<VisibilityGrantRequestDto> grants =
                            List.of(
                                    new VisibilityGrantRequestDto(
                                            GrantTargetType.DEPARTMENT, "dept_1", true));
                    SkillAdminDetailsResponse imported =
                            ctx.skillService()
                                    .importPackage(
                                            adminActor,
                                            zipV1,
                                            "key_imp_1",
                                            "v1",
                                            "department",
                                            "dept_1",
                                            grants);
                    assertThat(imported.slug()).isEqualTo("data-skill");
                    assertThat(imported.visibilityGrants()).hasSize(1);

                    // 同幂等键重放返回同一技能
                    SkillAdminDetailsResponse replay =
                            ctx.skillService()
                                    .importPackage(
                                            adminActor,
                                            zipV1,
                                            "key_imp_1",
                                            "v1",
                                            "department",
                                            "dept_1",
                                            grants);
                    assertThat(replay.id()).isEqualTo(imported.id());

                    // 同 slug 重复导入触发 409 skill_slug_conflict
                    assertThatThrownBy(
                                    () ->
                                            ctx.skillService()
                                                    .importPackage(
                                                            adminActor,
                                                            zipV1,
                                                            "key_imp_2",
                                                            "v1",
                                                            "department",
                                                            "dept_1",
                                                            grants))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("skill_slug_conflict");

                    // 添加包新版本 v2 并激活
                    SkillAdminDetailsResponse addedPkg =
                            ctx.skillService()
                                    .addAdminVersion(
                                            adminActor,
                                            imported.id(),
                                            zipV1,
                                            "key_av_1",
                                            "v2",
                                            true);
                    assertThat(addedPkg.version()).isEqualTo(2);

                    // 3. 管理端创建部门级 Markdown 技能 + 发版 + 版本分页 + 配置 + 软删除
                    AdminSkillMarkdownCreateRequest mdReq =
                            new AdminSkillMarkdownCreateRequest(
                                    "Prompt Helper",
                                    "Helps write prompts",
                                    "# Steps\n1. Think",
                                    VisibilityScope.DEPARTMENT,
                                    "dept_1",
                                    grants,
                                    "prompt-helper",
                                    true,
                                    true,
                                    "Help me");
                    SkillAdminDetailsResponse mdCreated =
                            ctx.skillService().createAdminMarkdown(adminActor, mdReq, "key_md_1");
                    assertThat(mdCreated.slug()).isEqualTo("prompt-helper");

                    // 普通成员可见已启用的部门技能
                    SkillListResponse dir = ctx.skillService().userDirectory(memberActor);
                    assertThat(dir.items())
                            .extracting(i -> i.slug())
                            .contains("prompt-helper");
                    assertThat(ctx.skillService().listEnabledSkillsForUser("u_mem")).hasSize(1);
                    assertThat(ctx.skillService().getVersionEntity(null)).isNull();
                    assertThat(ctx.skillService().getVersionEntity(mdCreated.currentVersionId()))
                            .isNotNull();
                    assertThat(ctx.skillService().listAdmin(adminActor, 1, 100).items()).hasSize(2);

                    SkillAdminDetailsResponse addedMd =
                            ctx.skillService()
                                    .addAdminMarkdownVersion(
                                            adminActor,
                                            mdCreated.id(),
                                            new AdminSkillMarkdownVersionRequest(
                                                    "Prompt Helper v2",
                                                    "Desc v2",
                                                    "Guide v2",
                                                    1,
                                                    "v2",
                                                    true),
                                            "key_amv_1");
                    assertThat(addedMd.version()).isEqualTo(2);

                    SkillVersionListResponse vList =
                            ctx.skillService().listVersions(adminActor, mdCreated.id(), 1, 10);
                    assertThat(vList.total()).isEqualTo(2);
                    assertThat(
                                    ctx.skillService()
                                            .getVersion(
                                                    adminActor,
                                                    mdCreated.id(),
                                                    mdCreated.currentVersionId())
                                            .id())
                            .isEqualTo(mdCreated.currentVersionId());

                    SkillAdminDetailsResponse configured =
                            ctx.skillService()
                                    .configureSkill(
                                            adminActor,
                                            mdCreated.id(),
                                            new SkillConfigurationRequest(
                                                    2,
                                                    mdCreated.currentVersionId(),
                                                    true,
                                                    true,
                                                    null,
                                                    true,
                                                    "Start"));
                    assertThat(configured.version()).isEqualTo(3);
                    assertThat(ctx.skillMapper().selectById(mdCreated.id()).getStarterPrompt())
                            .isEqualTo("Start");

                    // 传入空字符串清空开场提示并真实写入 PostgreSQL NULL
                    SkillAdminDetailsResponse clearedByBlank =
                            ctx.skillService()
                                    .configureSkill(
                                            adminActor,
                                            mdCreated.id(),
                                            new SkillConfigurationRequest(
                                                    3,
                                                    mdCreated.currentVersionId(),
                                                    true,
                                                    true,
                                                    null,
                                                    true,
                                                    "   "));
                    assertThat(clearedByBlank.version()).isEqualTo(4);
                    assertThat(clearedByBlank.starterPrompt()).isNull();
                    assertThat(ctx.skillMapper().selectById(mdCreated.id()).getStarterPrompt())
                            .isNull();

                    // 重新写入后：省略 starterPrompt 保留原值，显式 null 清空并落库 NULL
                    ctx.skillService()
                            .configureSkill(
                                    adminActor,
                                    mdCreated.id(),
                                    new SkillConfigurationRequest(
                                            4,
                                            mdCreated.currentVersionId(),
                                            true,
                                            true,
                                            null,
                                            true,
                                            "Again"));
                    SkillAdminDetailsResponse preserved =
                            ctx.skillService()
                                    .configureSkill(
                                            adminActor,
                                            mdCreated.id(),
                                            new SkillConfigurationRequest(
                                                    5,
                                                    mdCreated.currentVersionId(),
                                                    true,
                                                    true,
                                                    null,
                                                    true,
                                                    null,
                                                    false));
                    assertThat(preserved.starterPrompt()).isEqualTo("Again");
                    assertThat(ctx.skillMapper().selectById(mdCreated.id()).getStarterPrompt())
                            .isEqualTo("Again");

                    SkillAdminDetailsResponse clearedByExplicitNull =
                            ctx.skillService()
                                    .configureSkill(
                                            adminActor,
                                            mdCreated.id(),
                                            new SkillConfigurationRequest(
                                                    6,
                                                    mdCreated.currentVersionId(),
                                                    true,
                                                    true,
                                                    null,
                                                    true,
                                                    null,
                                                    true));
                    assertThat(clearedByExplicitNull.version()).isEqualTo(7);
                    assertThat(clearedByExplicitNull.starterPrompt()).isNull();
                    assertThat(ctx.skillMapper().selectById(mdCreated.id()).getStarterPrompt())
                            .isNull();

                    // 公司级技能禁止软删除，部门级技能允许软删除
                    SkillAdminDetailsResponse companySkill =
                            ctx.skillService()
                                    .createAdminMarkdown(
                                            adminActor,
                                            new AdminSkillMarkdownCreateRequest(
                                                    "Company Skill",
                                                    "Desc",
                                                    "Guide",
                                                    VisibilityScope.COMPANY,
                                                    null,
                                                    null,
                                                    "company-skill",
                                                    true,
                                                    false,
                                                    null),
                                            "key_comp_1");
                    assertThatThrownBy(
                                    () ->
                                            ctx.skillService()
                                                    .deleteAdminSkill(
                                                            adminActor, companySkill.id(), 1))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("company_skill_delete_unsupported");

                    ctx.skillService().deleteAdminSkill(adminActor, mdCreated.id(), 7);
                    assertThat(ctx.skillMapper().selectById(mdCreated.id()).getDeletedAt())
                            .isNotNull();

                    // 4. 真实脚本执行 + getExecution + openExecutionLog
                    assertThatThrownBy(
                                    () -> ctx.skillService().getExecution(adminActor, "call_missing"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("skill_execution_not_found");

                    SkillEntity pkgEntity = ctx.skillMapper().selectById(imported.id());
                    SkillVersionEntity pkgVer =
                            ctx.versionMapper().selectById(addedPkg.currentVersionId());
                    var outcome =
                            ctx.scriptExecutor()
                                    .executeScript(
                                            "run_1",
                                            "sess_1",
                                            "call_1",
                                            pkgEntity,
                                            pkgVer,
                                            "scripts/run.sh",
                                            Map.of(),
                                            List.of(),
                                            "u_admin");
                    assertThat(outcome.success()).isTrue();

                    SkillExecutionResponse execResp =
                            ctx.skillService().getExecution(adminActor, "call_1");
                    assertThat(execResp.status()).isEqualTo(SkillExecutionStatus.SUCCEEDED);
                    try (InputStream logIn =
                            ctx.skillService().openExecutionLog(adminActor, "call_1")) {
                        String logText = new String(logIn.readAllBytes(), StandardCharsets.UTF_8);
                        assertThat(logText).contains("log output");
                    }

                    // 5. 个人技能完整生命周期（创建/列表/详情/发版/启停/软删）
                    SkillAdminDetailsResponse pCreated =
                            ctx.personalSkillService()
                                    .createPersonal(
                                            memberActor,
                                            new SkillPersonalCreateRequest(
                                                    "My Note Skill", "Desc", "Guide"),
                                            "p_key_1");
                    assertThat(pCreated.visibilityScope()).isEqualTo(VisibilityScope.PERSONAL);
                    assertThat(ctx.personalSkillService().listPersonal(memberActor).items())
                            .hasSize(1);
                    assertThat(
                                    ctx.personalSkillService()
                                            .getPersonal(memberActor, pCreated.id())
                                            .id())
                            .isEqualTo(pCreated.id());

                    assertThatThrownBy(
                                    () ->
                                            ctx.personalSkillService()
                                                    .publishPersonalVersion(
                                                            memberActor,
                                                            pCreated.id(),
                                                            new SkillPersonalVersionRequest(
                                                                    "N2", "D2", "G2", 99),
                                                            "p_pub_1"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("skill_revision_conflict");

                    SkillAdminDetailsResponse pPub =
                            ctx.personalSkillService()
                                    .publishPersonalVersion(
                                            memberActor,
                                            pCreated.id(),
                                            new SkillPersonalVersionRequest("N2", "D2", "G2", 1),
                                            "p_pub_2");
                    assertThat(pPub.version()).isEqualTo(2);

                    SkillAdminDetailsResponse pToggled =
                            ctx.personalSkillService()
                                    .togglePersonal(
                                            memberActor,
                                            pCreated.id(),
                                            new SkillPersonalToggleRequest(false, 2));
                    assertThat(pToggled.enabled()).isFalse();

                    assertThatThrownBy(
                                    () ->
                                            ctx.personalSkillService()
                                                    .deletePersonal(memberActor, pCreated.id(), 0))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("skill_revision_invalid");
                    ctx.personalSkillService().deletePersonal(memberActor, pCreated.id(), 3);
                    assertThat(ctx.skillMapper().selectById(pCreated.id()).getDeletedAt())
                            .isNotNull();
                });
    }

    @Test
    void restrictedSkillSqlPushdownAndSlugReuseWorkProperly(@TempDir Path tempDir) throws Exception {
        SkillIntegrationTestSupport.withIsolatedPgAndMinio(
                "skill_restricted_sql",
                props -> props.tempRoot(tempDir.toString()),
                ctx -> {
                    Instant now = SkillIntegrationTestSupport.DEFAULT_NOW;
                    AuthContext superActor =
                            SkillIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "u_super", UserRole.SUPER_ADMIN, now);
                    AuthContext e2eActor =
                            SkillIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "u_e2e", UserRole.MEMBER, now);
                    AuthContext otherActor =
                            SkillIntegrationTestSupport.seedUser(
                                    ctx.jdbc(), "u_other", UserRole.MEMBER, now);

                    List<VisibilityGrantRequestDto> e2eGrant =
                            List.of(new VisibilityGrantRequestDto(GrantTargetType.USER, "u_e2e", false));

                    AdminSkillMarkdownCreateRequest req =
                            new AdminSkillMarkdownCreateRequest(
                                    "E2E Restricted Skill",
                                    "Only for e2e user",
                                    "# Guide\nDo work",
                                    VisibilityScope.RESTRICTED,
                                    null,
                                    e2eGrant,
                                    "e2e-restricted-skill",
                                    true,
                                    false,
                                    null);
                    SkillAdminDetailsResponse created =
                            ctx.skillService().createAdminMarkdown(superActor, req, "key_res_1");
                    assertThat(created.visibilityScope()).isEqualTo(VisibilityScope.RESTRICTED);
                    assertThat(created.ownerDepartmentId()).isNull();

                    // T-25: selectEnabledReadable 运行时隔离超管与未授权用户
                    assertThat(ctx.skillService().listEnabledSkillsForUser("u_e2e"))
                            .extracting(s -> s.getSlug())
                            .containsExactly("e2e-restricted-skill");
                    assertThat(ctx.skillService().listEnabledSkillsForUser("u_other")).isEmpty();
                    assertThat(ctx.skillService().listEnabledSkillsForUser("u_super")).isEmpty();
                    assertThat(ctx.skillService().userDirectory(e2eActor).items()).hasSize(1);
                    assertThat(ctx.skillService().userDirectory(otherActor).items()).isEmpty();
                    assertThat(ctx.skillService().userDirectory(superActor).items()).isEmpty();

                    // T-26: 管理端列表包含 restricted，同 slug 冲突，软删除后允许重建
                    assertThat(ctx.skillService().listAdmin(superActor, 1, 100).items())
                            .extracting(s -> s.slug())
                            .contains("e2e-restricted-skill");
                    assertThatThrownBy(
                                    () -> ctx.skillService().createAdminMarkdown(superActor, req, "key_res_2"))
                            .isInstanceOf(DomainException.class)
                            .hasMessage("skill_slug_conflict");

                    ctx.skillService().deleteAdminSkill(superActor, created.id(), created.version());
                    SkillAdminDetailsResponse recreated =
                            ctx.skillService().createAdminMarkdown(superActor, req, "key_res_3");
                    assertThat(recreated.slug()).isEqualTo("e2e-restricted-skill");
                });
    }
}
