package com.athena.llm.controller;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.config.JacksonConfig;
import com.athena.llm.LlmPostgresTestSupport;
import com.athena.security.enums.UserRole;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

class LlmControllerTest {

    @Test
    void allNineLlmEndpointsMatchContractWithRealPg() throws Exception {
        LlmPostgresTestSupport.withIsolatedSchema(
                "llm_ctrl_all",
                ctx -> {
                    Instant now = LlmPostgresTestSupport.DEFAULT_NOW;
                    AuthContext admin =
                            LlmPostgresTestSupport.seedUserWithActiveSession(
                                    ctx.jdbc(), "usr_sa", "ses_sa", UserRole.SUPER_ADMIN, now);
                    MockMvc mvc = ctx.mockMvc();

                    // 未认证请求返回 401
                    mvc.perform(get("/api/v1/models")).andExpect(status().isUnauthorized());

                    // 1. POST /api/v1/admin/llm/model-profiles（创建主模型 + 备用模型）
                    String createBody1 =
                            mvc.perform(
                                            post("/api/v1/admin/llm/model-profiles")
                                                    .requestAttr(
                                                            AuthPrecheckFilter
                                                                    .PRE_AUTH_CONTEXT_ATTR,
                                                            admin)
                                                    .contentType(MediaType.APPLICATION_JSON)
                                                    .content(
                                                            """
                                                            {
                                                              "name": "GPT-4o",
                                                              "base_url": "https://api.openai.com/v1",
                                                              "model": "gpt-4o",
                                                              "api_key": "sk-secret-1",
                                                              "context_window_tokens": 128000,
                                                              "max_output_tokens": 4096,
                                                              "scenario_label": "通用",
                                                              "scenario_description": "通用模型",
                                                              "supports_vision": true
                                                            }
                                                            """))
                                    .andExpect(status().isCreated())
                                    .andExpect(jsonPath("$.name").value("GPT-4o"))
                                    .andReturn()
                                    .getResponse()
                                    .getContentAsString();
                    JsonNode p1 = JacksonConfig.sharedJsonMapper().readTree(createBody1);
                    String p1Id = p1.get("id").asText();

                    String createBody2 =
                            mvc.perform(
                                            post("/api/v1/admin/llm/model-profiles")
                                                    .requestAttr(
                                                            AuthPrecheckFilter
                                                                    .PRE_AUTH_CONTEXT_ATTR,
                                                            admin)
                                                    .contentType(MediaType.APPLICATION_JSON)
                                                    .content(
                                                            """
                                                            {
                                                              "name": "Disposable",
                                                              "base_url": "https://api.openai.com/v1",
                                                              "model": "gpt-4o-mini",
                                                              "api_key": "sk-secret-2",
                                                              "context_window_tokens": 64000,
                                                              "max_output_tokens": 2048
                                                            }
                                                            """))
                                    .andExpect(status().isCreated())
                                    .andReturn()
                                    .getResponse()
                                    .getContentAsString();
                    String p2Id =
                            JacksonConfig.sharedJsonMapper().readTree(createBody2).get("id").asText();

                    // 2. PUT /api/v1/admin/llm/model-profiles/default
                    mvc.perform(
                                    put("/api/v1/admin/llm/model-profiles/default")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, admin)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content("{\"profile_id\":\"" + p1Id + "\"}"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.id").value(p1Id));

                    // 3. GET /api/v1/admin/llm/model-profiles
                    mvc.perform(
                                    get("/api/v1/admin/llm/model-profiles")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    admin))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.default_profile_id").value(p1Id))
                            .andExpect(jsonPath("$.items.length()").value(2));

                    // 4. PUT /api/v1/admin/llm/model-profiles/{profile_id}/enabled
                    mvc.perform(
                                    put("/api/v1/admin/llm/model-profiles/" + p2Id + "/enabled")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, admin)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content("{\"enabled\":false}"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.enabled").value(false));

                    // 5. PATCH /api/v1/admin/llm/model-profiles/{profile_id}
                    mvc.perform(
                                    patch("/api/v1/admin/llm/model-profiles/" + p1Id)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, admin)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content("{\"name\":\"GPT-4o Updated\"}"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.name").value("GPT-4o Updated"))
                            .andExpect(jsonPath("$.version").value(2));

                    // 6. DELETE /api/v1/admin/llm/model-profiles/{profile_id}
                    mvc.perform(
                                    delete("/api/v1/admin/llm/model-profiles/" + p2Id)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    admin))
                            .andExpect(status().isNoContent());

                    // 7. GET /api/v1/admin/llm/compression-policy（初始为空）
                    mvc.perform(
                                    get("/api/v1/admin/llm/compression-policy")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    admin))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.id").doesNotExist());

                    // 8. PUT /api/v1/admin/llm/compression-policy
                    mvc.perform(
                                    put("/api/v1/admin/llm/compression-policy")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, admin)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(
                                                    "{\"compression_model_profile_id\":\""
                                                            + p1Id
                                                            + "\"}"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.compression_model_profile_id").value(p1Id))
                            .andExpect(jsonPath("$.trigger_tokens").value(48000));

                    // 9. GET /api/v1/models
                    mvc.perform(
                                    get("/api/v1/models")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                    admin))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.default_model_id").value(p1Id))
                            .andExpect(jsonPath("$.items[0].id").value(p1Id))
                            .andExpect(jsonPath("$.items[0].is_default").value(true));
                });
    }
}
