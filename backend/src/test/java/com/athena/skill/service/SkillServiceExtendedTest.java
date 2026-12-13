package com.athena.skill.service;




import com.athena.skill.enums.SkillExecutionStatus;
import com.athena.security.enums.UserStatus;
import com.athena.security.enums.AuthProvider;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.access.model.AccessModels.ResolvedVisibilityConfig;
import com.athena.access.model.AccessModels.ResourceAccessTarget;
import com.athena.access.model.AccessModels.UserAccessSnapshot;
import com.athena.access.model.AccessModels.VisibilityGrantInput;
import com.athena.access.enums.GrantTargetType;
import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.access.service.AccessPolicyService;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.security.enums.UserRole;
import com.athena.access.enums.VisibilityScope;
import com.athena.skill.entity.SkillEntity;
import com.athena.skill.enums.SkillExecutionStatus;
import com.athena.skill.enums.SkillFormat;
import com.athena.skill.entity.SkillExecutionEntity;
import com.athena.skill.entity.SkillVersionEntity;
import com.athena.skill.mapper.SkillExecutionMapper;
import com.athena.skill.mapper.SkillMapper;
import com.athena.skill.mapper.SkillVersionMapper;
import com.athena.skill.model.SkillModels;
import com.athena.skill.model.SkillModels.AdminSkillMarkdownCreateRequest;
import com.athena.skill.model.SkillModels.AdminSkillMarkdownVersionRequest;
import com.athena.skill.model.SkillModels.SkillAdminDetailsResponse;
import com.athena.skill.model.SkillModels.SkillConfigurationRequest;
import com.athena.skill.model.SkillModels.SkillDependencyCheckResponse;
import com.athena.skill.model.SkillModels.SkillExecutionResponse;
import com.athena.skill.model.SkillModels.SkillListResponse;
import com.athena.skill.model.SkillModels.SkillManifest;
import com.athena.skill.model.SkillModels.SkillPersonalCreateRequest;
import com.athena.skill.model.SkillModels.SkillPersonalToggleRequest;
import com.athena.skill.model.SkillModels.SkillPersonalVersionRequest;
import com.athena.skill.model.SkillModels.SkillVersionListResponse;
import com.athena.skill.model.SkillModels.ValidatedSkillPackage;
import com.athena.skill.runtime.MarkdownSkillParser;
import com.athena.skill.runtime.SkillPackageService;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

class SkillServiceExtendedTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    private SkillMapper skillMapper;
    private SkillVersionMapper versionMapper;
    private SkillExecutionMapper executionMapper;
    private MarkdownSkillParser markdownParser;
    private SkillPackageService packageService;
    private AccessPolicyService accessPolicyService;
    private ObjectStorageService objectStorageService;
    private SkillService skillService;
    private PersonalSkillService personalSkillService;
    private AuthContext adminActor;
    private AuthContext memberActor;

    @BeforeEach
    void setUp() {
        skillMapper = mock(SkillMapper.class);
        versionMapper = mock(SkillVersionMapper.class);
        executionMapper = mock(SkillExecutionMapper.class);
        markdownParser = new MarkdownSkillParser();
        packageService = mock(SkillPackageService.class);
        accessPolicyService = mock(AccessPolicyService.class);
        objectStorageService = mock(ObjectStorageService.class);

        skillService = new SkillService(
                skillMapper,
                versionMapper,
                executionMapper,
                markdownParser,
                packageService,
                accessPolicyService,
                objectStorageService);
        personalSkillService = new PersonalSkillService(
                skillService, skillMapper, versionMapper, markdownParser);

        adminActor = new AuthContext(
                new AuthUser("u_admin", "a@b.com", "Admin", UserStatus.ACTIVE, UserRole.SUPER_ADMIN, AuthProvider.LOCAL, null, null, NOW, NOW),
                "ses_1");
        memberActor = new AuthContext(
                new AuthUser("u_mem", "m@b.com", "M", UserStatus.ACTIVE, UserRole.MEMBER, AuthProvider.LOCAL, null, null, NOW, NOW),
                "ses_2");
    }

    private static SkillEntity skill(String id, String slug, String scope, String format, String ownerId) {
        SkillEntity s = new SkillEntity();
        s.setId(id);
        s.setSlug(slug);
        s.setVisibilityScope(VisibilityScope.fromValue(scope));
        s.setOwnerId(ownerId);
        s.setFormat(SkillFormat.fromValue(format));
        s.setCurrentVersionId("ver_1");
        s.setEnabled(true);
        s.setScriptRequiresApproval(false);
        s.setFeatured(false);
        s.setVersion(1);
        s.setCreatedBy("u_admin");
        s.setCreatedAt(NOW);
        s.setUpdatedAt(NOW);
        return s;
    }

    private static SkillVersionEntity version(String id, String skillId, int ordinal) {
        SkillVersionEntity v = new SkillVersionEntity();
        v.setId(id);
        v.setSkillId(skillId);
        v.setOrdinal(ordinal);
        v.setLabel("v" + ordinal);
        v.setGuide("Guide text");
        v.setManifest(new SkillManifest(1, "my-skill", "My Skill", "Desc", List.of(), "Guide text", List.of(), List.of()));
        v.setDependencyRequirements(List.of());
        v.setDependencyCheck(SkillDependencyCheckResponse.defaultSatisfied(NOW));
        v.setCreatedBy("u_admin");
        v.setCreatedAt(NOW);
        return v;
    }

    @Test
    void directoryAndAdminListAndParseMarkdown() {
        SkillEntity s1 = skill("sk_1", "code-review", "company", "markdown", null);
        when(skillMapper.selectList(any())).thenReturn(List.of(s1));
        when(accessPolicyService.filterReadableTargets(eq("u_mem"), eq(ResourceType.SKILL), any()))
                .thenReturn(List.of(new ResourceAccessTarget(ResourceType.SKILL, "sk_1", VisibilityScope.COMPANY, null, null)));
        when(accessPolicyService.listGrantsForResources(eq(ResourceType.SKILL), any())).thenReturn(Map.of());
        when(versionMapper.selectById("ver_1")).thenReturn(version("ver_1", "sk_1", 1));

        SkillListResponse dir = skillService.userDirectory(memberActor);
        assertThat(dir.items()).hasSize(1);
        assertThat(skillService.listEnabledSkillsForUser("u_mem")).hasSize(1);
        assertThat(skillService.getVersionEntity(null)).isNull();
        assertThat(skillService.getVersionEntity("ver_1")).isNotNull();

        // Admin list
        assertThatThrownBy(() -> skillService.listAdmin(memberActor))
                .isInstanceOf(DomainException.class)
                .hasMessage("admin_required");
        when(accessPolicyService.getUserSnapshot("u_admin"))
                .thenReturn(new UserAccessSnapshot("u_admin", UserRole.SUPER_ADMIN, true, Set.of(), Set.of(), Set.of(), Set.of()));
        assertThat(skillService.listAdmin(adminActor).items()).hasSize(1);

        // Parse markdown
        byte[] md = "---\nname: My Skill\ndescription: Helpful\n---\n# Guide\nDo X".getBytes(StandardCharsets.UTF_8);
        assertThat(skillService.parseAdminMarkdown(adminActor, "my.md", md).name()).isEqualTo("My Skill");
        assertThat(personalSkillService.parsePersonalDocument("my.md", md).name()).isEqualTo("My Skill");
    }

    @Test
    void importPackage_createAdminMarkdown_addVersions_configure_andDelete() {
        byte[] zip = new byte[] {1, 2, 3};
        ValidatedSkillPackage pkg = new ValidatedSkillPackage(
                "data-skill", "Data Skill", "Desc", "Guide", List.of(), List.of(), List.of(),
                new SkillManifest(1, "data-skill", "Data Skill", "Desc", List.of(), "Guide", List.of(), List.of()),
                "sha256_pkg", 3, 10);
        when(packageService.validateZipBytes(zip)).thenReturn(pkg);
        when(accessPolicyService.resolveAndValidateVisibility(any(), eq(ResourceType.SKILL), any(), any(), any(), eq(true), any(), eq(false)))
                .thenReturn(new ResolvedVisibilityConfig(
                        VisibilityScope.DEPARTMENT, "dept_1",
                        List.of(new VisibilityGrantInput(GrantTargetType.DEPARTMENT, "dept_1", true))));
        when(accessPolicyService.canCreateResource("u_admin", ResourceType.SKILL, VisibilityScope.DEPARTMENT, "dept_1"))
                .thenReturn(true);
        when(skillMapper.selectCount(any())).thenReturn(0L);
        when(versionMapper.selectOne(any())).thenReturn(null);
        when(versionMapper.selectList(any())).thenReturn(List.of(version("ver_1", "sk_1", 1)));
        when(accessPolicyService.listGrants(eq(ResourceType.SKILL), any())).thenReturn(List.of());

        SkillAdminDetailsResponse imported = skillService.importPackage(
                adminActor, zip, "key_imp_1", "v1", "department", "dept_1", null);
        assertThat(imported.slug()).isEqualTo("data-skill");
        verify(packageService).uploadPackage(any(), eq(zip));
        verify(accessPolicyService).replaceResourceGrants(eq(ResourceType.SKILL), any(), any());

        // DB insert failure triggers package cleanup and 409 conflict
        when(skillMapper.insert(any(SkillEntity.class))).thenThrow(new DataIntegrityViolationException("dup"));
        assertThatThrownBy(() -> skillService.importPackage(adminActor, zip, "key_imp_2", "v1", "department", "dept_1", null))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_slug_conflict");
        verify(packageService).deletePackageQuietly(any());

        // Reset insert stub for createAdminMarkdown
        org.mockito.Mockito.reset(skillMapper);
        when(skillMapper.selectCount(any())).thenReturn(0L);
        AdminSkillMarkdownCreateRequest mdReq = new AdminSkillMarkdownCreateRequest(
                "Prompt Helper", "Helps write prompts", "# Steps\n1. Think",
                VisibilityScope.DEPARTMENT, "dept_1", null, "prompt-helper", true, true, "Help me");
        SkillAdminDetailsResponse mdCreated = skillService.createAdminMarkdown(adminActor, mdReq, "key_md_1");
        assertThat(mdCreated.slug()).isEqualTo("prompt-helper");

        // addAdminVersion (package)
        SkillEntity pkgSkill = skill("sk_pkg", "data-skill", "department", "package", null);
        pkgSkill.setOwnerDepartmentId("dept_1");
        when(skillMapper.selectByIdForUpdate("sk_pkg")).thenReturn(pkgSkill);
        when(versionMapper.selectMaxOrdinal("sk_pkg")).thenReturn(1);
        SkillAdminDetailsResponse addedPkg = skillService.addAdminVersion(adminActor, "sk_pkg", zip, "key_av_1", "v2", true);
        assertThat(addedPkg.version()).isEqualTo(2);

        // addAdminMarkdownVersion
        SkillEntity mdSkill = skill("sk_md", "prompt-helper", "department", "markdown", null);
        mdSkill.setOwnerDepartmentId("dept_1");
        when(skillMapper.selectByIdForUpdate("sk_md")).thenReturn(mdSkill);
        when(versionMapper.selectMaxOrdinal("sk_md")).thenReturn(1);
        AdminSkillMarkdownVersionRequest mvReq = new AdminSkillMarkdownVersionRequest(
                "Prompt Helper v2", "Desc v2", "Guide v2", 1, "v2", true);
        SkillAdminDetailsResponse addedMd = skillService.addAdminMarkdownVersion(adminActor, "sk_md", mvReq, "key_amv_1");
        assertThat(addedMd.version()).isEqualTo(2);

        // listVersions & getVersion
        when(skillMapper.selectById("sk_md")).thenReturn(mdSkill);
        when(versionMapper.selectById("ver_1")).thenReturn(version("ver_1", "sk_md", 1));
        SkillVersionListResponse vList = skillService.listVersions(adminActor, "sk_md", 1, 10);
        assertThat(vList.total()).isEqualTo(1);
        assertThat(skillService.getVersion(adminActor, "sk_md", "ver_1").id()).isEqualTo("ver_1");

        // configureSkill
        when(accessPolicyService.resolveAndValidateVisibility(any(), eq(ResourceType.SKILL), any(), any(), any(), eq(false), any(), eq(true)))
                .thenReturn(new ResolvedVisibilityConfig(VisibilityScope.DEPARTMENT, "dept_1", null));
        SkillConfigurationRequest cfgReq = new SkillConfigurationRequest(2, "ver_1", true, true, null, true, "Start");
        SkillAdminDetailsResponse configured = skillService.configureSkill(adminActor, "sk_md", cfgReq);
        assertThat(configured.version()).isEqualTo(3);

        // deleteAdminSkill: company skill rejected, dept skill succeeds
        SkillEntity compSkill = skill("sk_comp", "c1", "company", "markdown", null);
        when(skillMapper.selectByIdForUpdate("sk_comp")).thenReturn(compSkill);
        assertThatThrownBy(() -> skillService.deleteAdminSkill(adminActor, "sk_comp", 1))
                .isInstanceOf(DomainException.class)
                .hasMessage("company_skill_delete_unsupported");

        skillService.deleteAdminSkill(adminActor, "sk_md", 3);
        assertThat(mdSkill.getDeletedAt()).isNotNull();
    }

    @Test
    void getExecution_andOpenExecutionLog() {
        when(executionMapper.selectOne(any())).thenReturn(null);
        assertThatThrownBy(() -> skillService.getExecution(adminActor, "call_missing"))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_execution_not_found");

        SkillExecutionEntity exec = new SkillExecutionEntity();
        exec.setId("exec_1");
        exec.setToolCallId("call_1");
        exec.setSkillId("sk_1");
        exec.setSkillVersionId("ver_1");
        exec.setRunId("run_1");
        exec.setScriptPath("scripts/run.py");
        exec.setStatus(SkillExecutionStatus.SUCCEEDED);
        exec.setLogObjectKey("skill-logs/exec_1.log");
        exec.setCreatedAt(NOW);
        when(executionMapper.selectOne(any())).thenReturn(exec);

        SkillEntity s1 = skill("sk_1", "s1", "company", "package", null);
        when(skillMapper.selectById("sk_1")).thenReturn(s1);
        SkillExecutionResponse resp = skillService.getExecution(adminActor, "call_1");
        assertThat(resp.status()).isEqualTo(SkillExecutionStatus.SUCCEEDED);

        when(objectStorageService.getStream("skill-logs/exec_1.log"))
                .thenReturn(new ByteArrayInputStream("log output".getBytes(StandardCharsets.UTF_8)));
        assertThat(skillService.openExecutionLog(adminActor, "call_1")).isNotNull();

        exec.setLogObjectKey(null);
        assertThatThrownBy(() -> skillService.openExecutionLog(adminActor, "call_1"))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_execution_log_not_found");
    }

    @Test
    void personalSkillService_fullLifecycle() {
        when(versionMapper.selectOne(any())).thenReturn(null);
        SkillPersonalCreateRequest createReq = new SkillPersonalCreateRequest("My Note Skill", "Desc", "Guide");
        SkillAdminDetailsResponse created = personalSkillService.createPersonal(memberActor, createReq, "p_key_1");
        assertThat(created.visibilityScope()).isEqualTo(VisibilityScope.PERSONAL);
        verify(skillMapper).insert(any(SkillEntity.class));

        SkillEntity pSkill = skill("sk_p1", "my-note", "personal", "markdown", "u_mem");
        when(skillMapper.selectList(any())).thenReturn(List.of(pSkill));
        when(accessPolicyService.listGrantsForResources(eq(ResourceType.SKILL), any())).thenReturn(Map.of());
        when(versionMapper.selectById("ver_1")).thenReturn(version("ver_1", "sk_p1", 1));
        assertThat(personalSkillService.listPersonal(memberActor).items()).hasSize(1);

        when(skillMapper.selectById("sk_p1")).thenReturn(pSkill);
        when(versionMapper.selectList(any())).thenReturn(List.of(version("ver_1", "sk_p1", 1)));
        when(accessPolicyService.listGrants(ResourceType.SKILL, "sk_p1")).thenReturn(List.of());
        assertThat(personalSkillService.getPersonal(memberActor, "sk_p1").id()).isEqualTo("sk_p1");

        // publishPersonalVersion: conflict + success
        when(skillMapper.selectByIdForUpdate("sk_p1")).thenReturn(pSkill);
        assertThatThrownBy(() -> personalSkillService.publishPersonalVersion(
                memberActor, "sk_p1", new SkillPersonalVersionRequest("N2", "D2", "G2", 99), "p_pub_1"))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_revision_conflict");

        when(versionMapper.selectMaxOrdinal("sk_p1")).thenReturn(1);
        SkillAdminDetailsResponse pub = personalSkillService.publishPersonalVersion(
                memberActor, "sk_p1", new SkillPersonalVersionRequest("N2", "D2", "G2", 1), "p_pub_2");
        assertThat(pub.version()).isEqualTo(2);

        // togglePersonal
        SkillAdminDetailsResponse toggled = personalSkillService.togglePersonal(
                memberActor, "sk_p1", new SkillPersonalToggleRequest(false, 2));
        assertThat(toggled.enabled()).isFalse();

        // deletePersonal
        assertThatThrownBy(() -> personalSkillService.deletePersonal(memberActor, "sk_p1", 0))
                .isInstanceOf(DomainException.class)
                .hasMessage("skill_revision_invalid");
        personalSkillService.deletePersonal(memberActor, "sk_p1", 3);
        assertThat(pSkill.getDeletedAt()).isNotNull();
    }
}
