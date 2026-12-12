package com.athena.systemprompt.controller;




import com.athena.systemprompt.enums.SystemPromptKind;
import com.athena.org.enums.UserStatus;
import com.athena.org.enums.AuthProvider;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.security.model.AuthContext;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthUser;
import com.athena.security.enums.UserRole;
import com.athena.systemprompt.model.SystemPromptModels.SystemPromptVersionListResponse;
import com.athena.systemprompt.model.SystemPromptModels.SystemPromptVersionResponse;
import com.athena.systemprompt.model.SystemPromptModels.SystemPromptVersionSummary;
import com.athena.web.DomainException;
import com.athena.web.GlobalExceptionHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import com.athena.systemprompt.service.SystemPromptService;

class SystemPromptControllerTest {

    private SystemPromptService systemPromptService;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        systemPromptService = mock(SystemPromptService.class);

        ObjectMapper mapper = new ObjectMapper();
        mapper.findAndRegisterModules();
        mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

        SystemPromptController controller = new SystemPromptController(systemPromptService);
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .build();
    }

    private static AuthContext superAdminContext() {
        return new AuthContext(
                new AuthUser(
                        "usr_sa",
                        "sa@corp.com",
                        "SuperAdmin",
                        UserStatus.ACTIVE,
                        UserRole.SUPER_ADMIN,
                        AuthProvider.LOCAL,
                        null,
                        null,
                        Instant.now(),
                        Instant.now()),
                "ses_sa");
    }

    @Test
    void getListSaveRestoreAndCasConflict() throws Exception {
        AuthContext ctx = superAdminContext();
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        SystemPromptVersionResponse current = new SystemPromptVersionResponse(
                "sysp_1", SystemPromptKind.MAIN, "你是 Athena 助手", "usr_sa", now, null);

        when(systemPromptService.getCurrent(ctx, "main")).thenReturn(current);
        mvc.perform(
                        get("/api/v1/admin/system-prompts/main")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("sysp_1"))
                .andExpect(jsonPath("$.content").value("你是 Athena 助手"));

        when(systemPromptService.listVersions(ctx, "main", 1, 20))
                .thenReturn(
                        new SystemPromptVersionListResponse(
                                List.of(
                                        new SystemPromptVersionSummary(
                                                "sysp_1", SystemPromptKind.MAIN, "usr_sa", now, null)),
                                1,
                                20,
                                1));
        mvc.perform(
                        get("/api/v1/admin/system-prompts/main/versions")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].id").value("sysp_1"))
                .andExpect(jsonPath("$.items[0].content").doesNotExist());

        when(systemPromptService.getVersion(ctx, "main", "sysp_1")).thenReturn(current);
        mvc.perform(
                        get("/api/v1/admin/system-prompts/main/versions/sysp_1")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content").value("你是 Athena 助手"));

        SystemPromptVersionResponse v2 = new SystemPromptVersionResponse(
                "sysp_2", SystemPromptKind.MAIN, "新提示词", "usr_sa", now, null);
        when(systemPromptService.save(eq(ctx), eq("main"), any())).thenReturn(v2);
        mvc.perform(
                        post("/api/v1/admin/system-prompts/main/versions")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"content\":\"新提示词\",\"expected_current_version_id\":\"sysp_1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("sysp_2"));

        SystemPromptVersionResponse v3 = new SystemPromptVersionResponse(
                "sysp_3", SystemPromptKind.MAIN, "你是 Athena 助手", "usr_sa", now, "sysp_1");
        when(systemPromptService.restore(eq(ctx), eq("main"), any())).thenReturn(v3);
        mvc.perform(
                        post("/api/v1/admin/system-prompts/main/restore")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"source_version_id\":\"sysp_1\","
                                                + "\"expected_current_version_id\":\"sysp_2\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.restored_from_version_id").value("sysp_1"));

        when(systemPromptService.save(eq(ctx), eq("compression"), any()))
                .thenThrow(
                        new DomainException(
                                HttpStatus.CONFLICT, "system_prompt_version_conflict"));
        mvc.perform(
                        post("/api/v1/admin/system-prompts/compression/versions")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"content\":\"压缩\",\"expected_current_version_id\":\"stale\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("system_prompt_version_conflict"));
    }
}
