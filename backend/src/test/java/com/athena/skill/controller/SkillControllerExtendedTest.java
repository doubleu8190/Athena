package com.athena.skill.controller;






import com.athena.skill.enums.SkillFormat;
import com.athena.skill.enums.SkillExecutionStatus;
import com.athena.access.enums.VisibilityScope;
import com.athena.security.enums.UserStatus;
import com.athena.security.enums.AuthProvider;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.config.JacksonConfig;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.athena.security.model.AuthUser;
import com.athena.security.enums.UserRole;
import com.athena.skill.entity.SkillEntity;
import com.athena.skill.entity.SkillExecutionEntity;
import com.athena.skill.entity.SkillVersionEntity;
import com.athena.skill.model.SkillModels.SkillAdminDetailsResponse;
import com.athena.skill.model.SkillModels.SkillDependencyCheckResponse;
import com.athena.skill.model.SkillModels.SkillExecutionResponse;
import com.athena.skill.model.SkillModels.SkillListResponse;
import com.athena.skill.model.SkillModels.SkillManifest;
import com.athena.skill.model.SkillModels.SkillMarkdownParseResponse;
import com.athena.skill.model.SkillModels.SkillVersionListResponse;
import com.athena.skill.model.SkillModels.SkillVersionResponse;
import com.athena.skill.service.PersonalSkillService;
import com.athena.skill.service.SkillService;
import com.athena.web.GlobalExceptionHandler;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class SkillControllerExtendedTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    private SkillService skillService;
    private PersonalSkillService personalSkillService;
    private MockMvc mockMvc;
    private AuthContext auth;

    @BeforeEach
    void setUp() {
        skillService = mock(SkillService.class);
        personalSkillService = mock(PersonalSkillService.class);
        SkillController controller = new SkillController(skillService, personalSkillService);
        com.fasterxml.jackson.databind.ObjectMapper webMapper = JacksonConfig.sharedJsonMapper().copy()
                .setPropertyNamingStrategy(com.fasterxml.jackson.databind.PropertyNamingStrategies.SNAKE_CASE);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(webMapper))
                .build();
        auth = new AuthContext(
                new AuthUser("u1", "a@b.com", "Admin", UserStatus.ACTIVE, UserRole.SUPER_ADMIN, AuthProvider.LOCAL, null, null, NOW, NOW),
                "ses_1");
    }

    @Test
    void exercisesAllSkillEndpoints() throws Exception {
        SkillEntity sk = new SkillEntity();
        sk.setId("sk_1");
        sk.setSlug("slug-1");
        sk.setVisibilityScope(VisibilityScope.COMPANY);
        sk.setFormat(SkillFormat.MARKDOWN);
        sk.setCurrentVersionId("ver_1");
        sk.setEnabled(true);
        sk.setScriptRequiresApproval(false);
        sk.setFeatured(false);
        sk.setVersion(1);
        sk.setCreatedBy("u1");
        sk.setCreatedAt(NOW);
        sk.setUpdatedAt(NOW);

        SkillVersionEntity verEntity = new SkillVersionEntity();
        verEntity.setId("ver_1");
        verEntity.setSkillId("sk_1");
        verEntity.setOrdinal(1);
        verEntity.setLabel("v1");
        verEntity.setGuide("Guide");
        verEntity.setManifest(new SkillManifest(1, "slug-1", "Name", "Desc", List.of(), "Guide", List.of(), List.of()));
        verEntity.setDependencyRequirements(List.of());
        verEntity.setDependencyCheck(SkillDependencyCheckResponse.defaultSatisfied(NOW));
        verEntity.setCreatedBy("u1");
        verEntity.setCreatedAt(NOW);

        SkillExecutionEntity execEntity = new SkillExecutionEntity();
        execEntity.setId("exec_1");
        execEntity.setToolCallId("call_1");
        execEntity.setSkillId("sk_1");
        execEntity.setSkillVersionId("ver_1");
        execEntity.setRunId("run_1");
        execEntity.setScriptPath("scripts/a.py");
        execEntity.setStatus(SkillExecutionStatus.SUCCEEDED);
        execEntity.setCreatedAt(NOW);

        SkillListResponse emptyList = new SkillListResponse(List.of());
        SkillMarkdownParseResponse parsed = new SkillMarkdownParseResponse("Name", "Desc", "Guide");
        SkillAdminDetailsResponse details = SkillAdminDetailsResponse.from(sk, verEntity, List.of(), List.of(verEntity));
        SkillVersionResponse ver = SkillVersionResponse.fromEntity(verEntity);
        SkillExecutionResponse execResp = SkillExecutionResponse.fromEntity(execEntity);

        when(skillService.userDirectory(auth)).thenReturn(emptyList);
        when(personalSkillService.listPersonal(auth)).thenReturn(emptyList);
        when(personalSkillService.parsePersonalDocument(eq("s.md"), any())).thenReturn(parsed);
        when(personalSkillService.createPersonal(eq(auth), any(), eq("k1"))).thenReturn(details);
        when(personalSkillService.getPersonal(auth, "sk_1")).thenReturn(details);
        when(personalSkillService.publishPersonalVersion(eq(auth), eq("sk_1"), any(), eq("k2"))).thenReturn(details);
        when(personalSkillService.togglePersonal(eq(auth), eq("sk_1"), any())).thenReturn(details);

        when(skillService.listAdmin(auth)).thenReturn(emptyList);
        when(skillService.importPackage(eq(auth), any(), eq("k3"), any(), eq("company"), any(), any())).thenReturn(details);
        when(skillService.parseAdminMarkdown(eq(auth), eq("s.md"), any())).thenReturn(parsed);
        when(skillService.createAdminMarkdown(eq(auth), any(), eq("k4"))).thenReturn(details);
        when(skillService.getAdminDetails(auth, "sk_1")).thenReturn(details);
        when(skillService.addAdminVersion(eq(auth), eq("sk_1"), any(), eq("k5"), any(), eq(true))).thenReturn(details);
        when(skillService.addAdminMarkdownVersion(eq(auth), eq("sk_1"), any(), eq("k6"))).thenReturn(details);
        when(skillService.listVersions(auth, "sk_1", 1, 20)).thenReturn(new SkillVersionListResponse(List.of(ver), 1, 1, 20));
        when(skillService.getVersion(auth, "sk_1", "ver_1")).thenReturn(ver);
        when(skillService.configureSkill(eq(auth), eq("sk_1"), any())).thenReturn(details);
        when(skillService.getExecution(auth, "call_1")).thenReturn(execResp);
        when(skillService.openExecutionLog(auth, "call_1"))
                .thenReturn(new ByteArrayInputStream("log".getBytes(StandardCharsets.UTF_8)));

        mockMvc.perform(get("/api/v1/skills").requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/me/skills").requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)).andExpect(status().isOk());
        mockMvc.perform(multipart("/api/v1/me/skills/parse").file(new MockMultipartFile("file", "s.md", "text/markdown", "x".getBytes()))
                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)).andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/me/skills").requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)
                .header("Idempotency-Key", "k1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"N\",\"description\":\"D\",\"guide\":\"G\"}")).andExpect(status().isCreated());
        mockMvc.perform(get("/api/v1/me/skills/sk_1").requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)).andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/me/skills/sk_1/versions").requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)
                .header("Idempotency-Key", "k2").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"N\",\"description\":\"D\",\"guide\":\"G\",\"expected_version\":1}")).andExpect(status().isCreated());
        mockMvc.perform(patch("/api/v1/me/skills/sk_1").requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)
                .contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false,\"expected_version\":1}")).andExpect(status().isOk());
        mockMvc.perform(delete("/api/v1/me/skills/sk_1").param("expected_version", "1")
                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)).andExpect(status().isNoContent());

        mockMvc.perform(get("/api/v1/admin/skills").requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)).andExpect(status().isOk());
        mockMvc.perform(multipart("/api/v1/admin/skills/import").file(new MockMultipartFile("package", "p.zip", "application/zip", "z".getBytes()))
                .header("Idempotency-Key", "k3").requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)).andExpect(status().isCreated());
        mockMvc.perform(multipart("/api/v1/admin/skills/parse-markdown").file(new MockMultipartFile("file", "s.md", "text/markdown", "x".getBytes()))
                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)).andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/admin/skills/markdown").requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)
                .header("Idempotency-Key", "k4").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"N\",\"description\":\"D\",\"guide\":\"G\"}")).andExpect(status().isCreated());
        mockMvc.perform(get("/api/v1/admin/skills/sk_1").requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)).andExpect(status().isOk());
        mockMvc.perform(multipart("/api/v1/admin/skills/sk_1/versions").file(new MockMultipartFile("package", "p.zip", "application/zip", "z".getBytes()))
                .header("Idempotency-Key", "k5").requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)).andExpect(status().isCreated());
        mockMvc.perform(post("/api/v1/admin/skills/sk_1/versions/markdown").requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)
                .header("Idempotency-Key", "k6").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"N\",\"description\":\"D\",\"guide\":\"G\",\"expected_version\":1}")).andExpect(status().isCreated());
        mockMvc.perform(get("/api/v1/admin/skills/sk_1/versions").requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/admin/skills/sk_1/versions/ver_1").requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)).andExpect(status().isOk());
        mockMvc.perform(patch("/api/v1/admin/skills/sk_1").requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"expected_version\":1,\"current_version_id\":\"ver_1\",\"enabled\":true,\"script_requires_approval\":false}")).andExpect(status().isOk());
        mockMvc.perform(delete("/api/v1/admin/skills/sk_1").param("expected_version", "1")
                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)).andExpect(status().isNoContent());
        mockMvc.perform(get("/api/v1/admin/skill-executions/call_1").requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/admin/skill-executions/call_1/log").requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, auth)).andExpect(status().isOk());
    }
}
