package com.athena.llm.controller;





import com.athena.llm.enums.TokenizerEncoding;
import com.athena.llm.enums.LlmProtocol;
import com.athena.security.enums.UserStatus;
import com.athena.security.enums.AuthProvider;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.llm.model.LlmModels.CompressionPolicyResponse;
import com.athena.llm.model.LlmModels.ModelProfileListResponse;
import com.athena.llm.model.LlmModels.ModelProfileResponse;
import com.athena.llm.model.LlmModels.UserModelCatalogItemResponse;
import com.athena.llm.model.LlmModels.UserModelCatalogResponse;
import com.athena.security.model.AuthContext;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthUser;
import com.athena.security.enums.UserRole;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import com.athena.llm.service.ModelProfileService;

class LlmControllerTest {

    private ModelProfileService modelProfileService;
    private MockMvc mvc;
    private final Instant now = Instant.parse("2026-01-01T00:00:00Z");

    @BeforeEach
    void setUp() {
        modelProfileService = mock(ModelProfileService.class);

        ObjectMapper mapper = new ObjectMapper();
        mapper.findAndRegisterModules();
        mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

        LlmController controller = new LlmController(modelProfileService);
        mvc =
                MockMvcBuilders.standaloneSetup(controller)
                        .setControllerAdvice(new GlobalExceptionHandler())
                        .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                        .build();
    }

    private AuthContext adminCtx() {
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
                        now,
                        now),
                "ses_sa");
    }

    private ModelProfileResponse sampleProfile() {
        return new ModelProfileResponse(
                "llmprof_1",
                "GPT-4o",
                LlmProtocol.CHAT_COMPLETIONS,
                "https://api.openai.com/v1",
                "gpt-4o",
                128_000,
                TokenizerEncoding.O200K_BASE,
                true,
                true,
                false,
                4096,
                120,
                300,
                4,
                0.2,
                true,
                true,
                "通用",
                "通用模型",
                true,
                1,
                now,
                now);
    }

    @Test
    void allNineLlmEndpointsMatchContract() throws Exception {
        AuthContext ctx = adminCtx();
        ModelProfileResponse profile = sampleProfile();

        // 1. GET /api/v1/admin/llm/model-profiles
        when(modelProfileService.listWithDefault(ctx))
                .thenReturn(new ModelProfileListResponse(List.of(profile), "llmprof_1"));
        mvc.perform(
                        get("/api/v1/admin/llm/model-profiles")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.default_profile_id").value("llmprof_1"))
                .andExpect(jsonPath("$.items[0].id").value("llmprof_1"));

        // 2. POST /api/v1/admin/llm/model-profiles
        when(modelProfileService.create(eq(ctx), any())).thenReturn(profile);
        mvc.perform(
                        post("/api/v1/admin/llm/model-profiles")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {
                                          "name": "GPT-4o",
                                          "base_url": "https://api.openai.com/v1",
                                          "model": "gpt-4o",
                                          "api_key": "sk-secret",
                                          "context_window_tokens": 128000,
                                          "max_output_tokens": 4096
                                        }
                                        """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value("llmprof_1"));

        // 3. PUT /api/v1/admin/llm/model-profiles/{profile_id}/enabled
        when(modelProfileService.setEnabled(ctx, "llmprof_1", false)).thenReturn(profile);
        mvc.perform(
                        put("/api/v1/admin/llm/model-profiles/llmprof_1/enabled")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"enabled\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("llmprof_1"));

        // 4. PATCH /api/v1/admin/llm/model-profiles/{profile_id}
        when(modelProfileService.update(eq(ctx), eq("llmprof_1"), any())).thenReturn(profile);
        mvc.perform(
                        patch("/api/v1/admin/llm/model-profiles/llmprof_1")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"name\":\"GPT-4o Updated\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("llmprof_1"));

        // 5. DELETE /api/v1/admin/llm/model-profiles/{profile_id}
        mvc.perform(
                        delete("/api/v1/admin/llm/model-profiles/llmprof_1")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isNoContent());
        verify(modelProfileService).delete(ctx, "llmprof_1");

        // 6. PUT /api/v1/admin/llm/model-profiles/default
        when(modelProfileService.setDefault(ctx, "llmprof_1")).thenReturn(profile);
        mvc.perform(
                        put("/api/v1/admin/llm/model-profiles/default")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"profile_id\":\"llmprof_1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("llmprof_1"));

        // 7. GET /api/v1/admin/llm/compression-policy
        when(modelProfileService.getCompressionPolicy(ctx))
                .thenReturn(CompressionPolicyResponse.empty());
        mvc.perform(
                        get("/api/v1/admin/llm/compression-policy")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").doesNotExist());

        // 8. PUT /api/v1/admin/llm/compression-policy
        when(modelProfileService.setCompressionPolicy(eq(ctx), any()))
                .thenReturn(
                        new CompressionPolicyResponse(
                                "cmpol_1", "llmprof_1", 48000L, 0.25, 20000L, 0.08, 4000L, now));
        mvc.perform(
                        put("/api/v1/admin/llm/compression-policy")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"compression_model_profile_id\":\"llmprof_1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("cmpol_1"));

        // 9. GET /api/v1/models
        when(modelProfileService.listUserCatalog())
                .thenReturn(
                        new UserModelCatalogResponse(
                                List.of(
                                        new UserModelCatalogItemResponse(
                                                "llmprof_1", "GPT-4o", "通用", "通用模型", true, true)),
                                "llmprof_1"));
        mvc.perform(
                        get("/api/v1/models")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.default_model_id").value("llmprof_1"))
                .andExpect(jsonPath("$.items[0].is_default").value(true));
    }
}
