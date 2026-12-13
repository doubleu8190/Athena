package com.athena.skill.service;



import com.athena.skill.enums.SkillFormat;
import com.athena.security.enums.AuthProvider;
import com.athena.security.enums.UserStatus;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.access.model.AccessModels.ResolvedVisibilityConfig;
import com.athena.access.service.AccessPolicyService;
import com.athena.access.enums.ResourceType;
import com.athena.access.enums.VisibilityScope;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.security.enums.UserRole;
import com.athena.skill.model.SkillModels.SkillAdminDetailsResponse;
import com.athena.skill.model.SkillModels.SkillPersonalCreateRequest;
import com.athena.skill.model.SkillModels.SkillPersonalToggleRequest;
import com.athena.storage.ObjectStorageService;
import com.athena.web.DomainException;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import com.athena.access.enums.VisibilityScope;
import com.athena.skill.entity.SkillEntity;
import com.athena.skill.enums.SkillFormat;
import com.athena.skill.entity.SkillVersionEntity;
import com.athena.skill.mapper.SkillExecutionMapper;
import com.athena.skill.mapper.SkillMapper;
import com.athena.skill.mapper.SkillVersionMapper;
import com.athena.skill.runtime.MarkdownSkillParser;
import com.athena.skill.runtime.SkillPackageService;

class SkillServiceTest {

    private SkillMapper skillMapper;
    private SkillVersionMapper versionMapper;
    private SkillExecutionMapper executionMapper;
    private MarkdownSkillParser markdownParser;
    private SkillPackageService packageService;
    private AccessPolicyService accessPolicyService;
    private ObjectStorageService objectStorageService;
    private SkillService service;
    private PersonalSkillService personalSkillService;

    @BeforeEach
    void setUp() {
        skillMapper = mock(SkillMapper.class);
        versionMapper = mock(SkillVersionMapper.class);
        executionMapper = mock(SkillExecutionMapper.class);
        markdownParser = new MarkdownSkillParser();
        objectStorageService = mock(ObjectStorageService.class);
        packageService = new SkillPackageService(objectStorageService);
        accessPolicyService = mock(AccessPolicyService.class);
        service =
                new SkillService(
                        skillMapper,
                        versionMapper,
                        executionMapper,
                        markdownParser,
                        packageService,
                        accessPolicyService,
                        objectStorageService);
        personalSkillService =
                new PersonalSkillService(
                        service, skillMapper, versionMapper, markdownParser);
    }

    @Test
    void packageServiceBlocksZipSlipPathTraversal() throws Exception {
        byte[] maliciousZip = buildZip(new String[][] {
            {"SKILL.md", "---\nname: 测试\ndescription: 描述\nslug: demo-skill\n---\n指南"},
            {"../../etc/passwd", "root:x:0:0"}
        });

        DomainException ex =
                assertThrows(
                        DomainException.class, () -> packageService.validateZipBytes(maliciousZip));
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, ex.getStatus());
        assertEquals("skill_zip_path_invalid", ex.getCode());
    }

    private static AuthContext ctx(String id, UserRole role) {
        Instant t = Instant.parse("2026-06-01T00:00:00Z");
        return new AuthContext(
                new AuthUser(id, id + "@athena.local", id, UserStatus.ACTIVE, role, AuthProvider.LOCAL, null, null, t, t),
                "sess_" + id);
    }

    @Test
    void personalSkillCannotBeAccessedByOtherUserOrAdminEndpoint() {
        AuthContext otherAuth = ctx("usr_other", UserRole.MEMBER);

        SkillEntity personal = new SkillEntity();
        personal.setId("skill_p1");
        personal.setSlug("my-note");
        personal.setVisibilityScope(VisibilityScope.PERSONAL);
        personal.setOwnerId("usr_owner");
        personal.setFormat(SkillFormat.MARKDOWN);
        personal.setVersion(1);
        when(skillMapper.selectById("skill_p1")).thenReturn(personal);

        DomainException ex =
                assertThrows(
                        DomainException.class,
                        () -> personalSkillService.getPersonal(otherAuth, "skill_p1"));
        assertEquals(HttpStatus.NOT_FOUND, ex.getStatus());
        assertEquals("skill_not_found", ex.getCode());

        // 管理员端点同样不可越权管理个人技能
        AuthContext adminAuth = ctx("usr_admin", UserRole.SUPER_ADMIN);
        DomainException adminEx =
                assertThrows(
                        DomainException.class,
                        () -> service.getAdminDetails(adminAuth, "skill_p1"));
        assertEquals(HttpStatus.NOT_FOUND, adminEx.getStatus());
    }

    @Test
    void togglePersonalRejectsRevisionConflict() {
        AuthContext auth = ctx("usr_1", UserRole.MEMBER);

        SkillEntity personal = new SkillEntity();
        personal.setId("skill_p1");
        personal.setVisibilityScope(VisibilityScope.PERSONAL);
        personal.setOwnerId("usr_1");
        personal.setVersion(3);
        when(skillMapper.selectByIdForUpdate("skill_p1")).thenReturn(personal);

        DomainException ex =
                assertThrows(
                        DomainException.class,
                        () ->
                                personalSkillService.togglePersonal(
                                        auth,
                                        "skill_p1",
                                        new SkillPersonalToggleRequest(false, 2)));
        assertEquals(HttpStatus.CONFLICT, ex.getStatus());
        assertEquals("skill_revision_conflict", ex.getCode());
        verify(skillMapper, never()).updateById(any(SkillEntity.class));
    }

    @Test
    void deptAdminImportRejectsUnauthorizedDepartmentScope() {
        AuthContext auth = ctx("usr_dept_admin", UserRole.DEPT_ADMIN);

        byte[] validZip =
                buildZip(
                        new String[][] {
                            {
                                "SKILL.md",
                                "---\nname: 财务脚本\ndescription: 对账\nslug: fin-check\n---\n指南"
                            }
                        });

        when(accessPolicyService.resolveAndValidateVisibility(
                        eq("usr_dept_admin"),
                        eq(ResourceType.SKILL),
                        eq(VisibilityScope.DEPARTMENT),
                        eq("dept_other"),
                        any(),
                        eq(true),
                        any(),
                        eq(false)))
                .thenReturn(new ResolvedVisibilityConfig(VisibilityScope.DEPARTMENT, "dept_other", List.of()));
        when(accessPolicyService.canCreateResource(
                        "usr_dept_admin",
                        ResourceType.SKILL,
                        VisibilityScope.DEPARTMENT,
                        "dept_other"))
                .thenReturn(false);

        DomainException ex =
                assertThrows(
                        DomainException.class,
                        () ->
                                service.importPackage(
                                        auth,
                                        validZip,
                                        "idem-1",
                                        "v1",
                                        "department",
                                        "dept_other",
                                        null));
        assertEquals(HttpStatus.FORBIDDEN, ex.getStatus());
        assertEquals("permission_denied", ex.getCode());
        verify(objectStorageService, never()).putBytes(any(), any(), any());
    }

    @Test
    void createPersonalPersistsSkillAndVersion() {
        AuthContext auth = ctx("usr_1", UserRole.MEMBER);

        when(versionMapper.selectOne(any())).thenReturn(null);
        when(versionMapper.selectList(any())).thenReturn(List.of());
        when(accessPolicyService.listGrants(eq(ResourceType.SKILL), any())).thenReturn(List.of());

        SkillAdminDetailsResponse res =
                personalSkillService.createPersonal(
                        auth,
                        new SkillPersonalCreateRequest("代码审查", "辅助审查 PR", "# 审查清单\n1. 安全"),
                        "idem-create-1");
        assertEquals(VisibilityScope.PERSONAL, res.visibilityScope());
        assertEquals(SkillFormat.MARKDOWN, res.format());
        assertEquals("代码审查", res.name());
        verify(skillMapper).insert(any(SkillEntity.class));
        verify(versionMapper).insert(any(SkillVersionEntity.class));
    }

    private static byte[] buildZip(String[][] entries) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
                for (String[] pair : entries) {
                    zos.putNextEntry(new ZipEntry(pair[0]));
                    zos.write(pair[1].getBytes(StandardCharsets.UTF_8));
                    zos.closeEntry();
                }
            }
            return baos.toByteArray();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
