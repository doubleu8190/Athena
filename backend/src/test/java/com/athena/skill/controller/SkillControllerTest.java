package com.athena.skill.controller;





import com.athena.skill.enums.SkillFormat;
import com.athena.access.enums.VisibilityScope;
import com.athena.security.enums.UserStatus;
import com.athena.security.enums.AuthProvider;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.security.model.AuthContext;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthUser;
import com.athena.security.enums.UserRole;
import com.athena.skill.model.SkillModels.SkillAdminDetailsResponse;
import com.athena.skill.model.SkillModels.SkillListResponse;
import com.athena.skill.model.SkillModels.SkillMarkdownParseResponse;
import com.athena.skill.model.SkillModels.SkillSummaryResponse;
import com.athena.web.GlobalExceptionHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import com.athena.skill.service.PersonalSkillService;
import com.athena.skill.service.SkillService;

class SkillControllerTest {

    private SkillService skillService;
    private PersonalSkillService personalSkillService;
    private MockMvc mvc;
    private final Instant now = Instant.parse("2026-06-01T00:00:00Z");

    @BeforeEach
    void setUp() {
        skillService = mock(SkillService.class);
        personalSkillService = mock(PersonalSkillService.class);
        ObjectMapper mapper = new ObjectMapper();
        mapper.findAndRegisterModules();
        mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

        mvc =
                MockMvcBuilders.standaloneSetup(
                                new SkillController(skillService, personalSkillService))
                        .setControllerAdvice(new GlobalExceptionHandler())
                        .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                        .build();
    }

    @Test
    void userDirectoryAndPersonalSkillEndpointsRouteCorrectly() throws Exception {
        AuthContext userAuth =
                new AuthContext(
                        new AuthUser(
                                "usr_1",
                                "u1@athena.local",
                                "用户",
                                UserStatus.ACTIVE,
                                UserRole.MEMBER,
                                AuthProvider.LOCAL,
                                null,
                                null,
                                now,
                                now),
                        "sess_1");

        SkillSummaryResponse summary =
                new SkillSummaryResponse(
                        "skill_1",
                        "weekly-report",
                        VisibilityScope.COMPANY,
                        "周报助手",
                        "生成周报",
                        "ver_1",
                        "v1",
                        true,
                        false,
                        1,
                        now,
                        null,
                        null,
                        List.of(),
                        SkillFormat.MARKDOWN,
                        false,
                        false,
                        null);
        when(skillService.userDirectory(any())).thenReturn(new SkillListResponse(List.of(summary)));

        mvc.perform(
                        get("/api/v1/skills")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, userAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].slug").value("weekly-report"));

        when(personalSkillService.parsePersonalDocument(eq("note.md"), any()))
                .thenReturn(new SkillMarkdownParseResponse("笔记", "整理笔记", "# 正文"));
        MockMultipartFile mdFile =
                new MockMultipartFile("file", "note.md", "text/markdown", "# 正文".getBytes());
        mvc.perform(
                        MockMvcRequestBuilders.multipart("/api/v1/me/skills/parse")
                                .file(mdFile)
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, userAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("笔记"));

        SkillAdminDetailsResponse details =
                new SkillAdminDetailsResponse(
                        "skill_p1",
                        "my-note",
                        VisibilityScope.PERSONAL,
                        "个人技能",
                        "描述",
                        "ver_1",
                        "v1",
                        true,
                        false,
                        1,
                        now,
                        null,
                        null,
                        List.of(),
                        SkillFormat.MARKDOWN,
                        false,
                        false,
                        null,
                        List.of());
        when(personalSkillService.createPersonal(any(), any(), eq("idem-1"))).thenReturn(details);

        mvc.perform(
                        post("/api/v1/me/skills")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, userAuth)
                                .header("Idempotency-Key", "idem-1")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"name\":\"个人技能\",\"description\":\"描述\",\"guide\":\"# 指南\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value("skill_p1"));

        mvc.perform(
                        delete("/api/v1/me/skills/skill_p1")
                                .param("expected_version", "1")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, userAuth))
                .andExpect(status().isNoContent());
        verify(personalSkillService).deletePersonal(any(), eq("skill_p1"), eq(1));
    }

    @Test
    void adminSkillAndExecutionEndpointsRouteCorrectly() throws Exception {
        AuthContext adminAuth =
                new AuthContext(
                        new AuthUser(
                                "usr_admin",
                                "admin@athena.local",
                                "管理员",
                                UserStatus.ACTIVE,
                                UserRole.SUPER_ADMIN,
                                AuthProvider.LOCAL,
                                null,
                                null,
                                now,
                                now),
                        "sess_admin");

        SkillAdminDetailsResponse details =
                new SkillAdminDetailsResponse(
                        "skill_c1",
                        "corp-skill",
                        VisibilityScope.COMPANY,
                        "企业技能",
                        "描述",
                        "ver_1",
                        "v1",
                        true,
                        true,
                        2,
                        now,
                        null,
                        null,
                        List.of(),
                        SkillFormat.PACKAGE,
                        true,
                        false,
                        null,
                        List.of());
        when(skillService.configureSkill(any(), eq("skill_c1"), any())).thenReturn(details);

        mvc.perform(
                        patch("/api/v1/admin/skills/skill_c1")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, adminAuth)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {
                                          "expected_version": 1,
                                          "current_version_id": "ver_1",
                                          "enabled": true,
                                          "script_requires_approval": true
                                        }
                                        """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(2))
                .andExpect(jsonPath("$.script_requires_approval").value(true));

        mvc.perform(
                        get("/api/v1/admin/skills/skill_c1/versions")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, adminAuth))
                .andExpect(status().isOk());
    }

    @Test
    void adminSkillPackageImportAndVersionUsePackageMultipartPart() throws Exception {
        AuthContext adminAuth =
                new AuthContext(
                        new AuthUser(
                                "usr_admin",
                                "admin@athena.local",
                                "管理员",
                                UserStatus.ACTIVE,
                                UserRole.SUPER_ADMIN,
                                AuthProvider.LOCAL,
                                null,
                                null,
                                now,
                                now),
                        "sess_admin");

        SkillAdminDetailsResponse details =
                new SkillAdminDetailsResponse(
                        "skill_pkg_1",
                        "e2e-calc-skill",
                        VisibilityScope.DEPARTMENT,
                        "计算技能",
                        "描述",
                        "ver_1",
                        "v1",
                        false,
                        false,
                        1,
                        now,
                        null,
                        null,
                        List.of(),
                        SkillFormat.PACKAGE,
                        true,
                        false,
                        null,
                        List.of());
        when(skillService.importPackage(any(), any(), eq("idem-import"), isNull(), eq("department"), isNull(), isNull()))
                .thenReturn(details);
        when(skillService.addAdminVersion(any(), eq("skill_pkg_1"), any(), eq("idem-ver"), eq("v2"), eq(true)))
                .thenReturn(details);

        MockMultipartFile importZip =
                new MockMultipartFile("package", "calc.zip", "application/zip", new byte[] {80, 75, 3, 4});
        mvc.perform(
                        MockMvcRequestBuilders.multipart("/api/v1/admin/skills/import")
                                .file(importZip)
                                .param("visibility_scope", "department")
                                .header("Idempotency-Key", "idem-import")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, adminAuth))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value("skill_pkg_1"))
                .andExpect(jsonPath("$.slug").value("e2e-calc-skill"))
                .andExpect(jsonPath("$.visibility_scope").value("department"));
        verify(skillService)
                .importPackage(any(), any(), eq("idem-import"), isNull(), eq("department"), isNull(), isNull());

        MockMultipartFile versionZip =
                new MockMultipartFile("package", "calc-v2.zip", "application/zip", new byte[] {80, 75, 3, 4});
        mvc.perform(
                        MockMvcRequestBuilders.multipart("/api/v1/admin/skills/skill_pkg_1/versions")
                                .file(versionZip)
                                .param("label", "v2")
                                .header("Idempotency-Key", "idem-ver")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, adminAuth))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value("skill_pkg_1"));
        verify(skillService)
                .addAdminVersion(any(), eq("skill_pkg_1"), any(), eq("idem-ver"), eq("v2"), eq(true));
    }
}
