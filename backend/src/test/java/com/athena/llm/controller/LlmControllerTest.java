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
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

class LlmControllerTest {

    @Test
    void allSixteenLlmEndpointsMatchContractWithRealPg() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/models", exchange -> sendJson(
                exchange, 200, """
                {"object":"list","data":[{"id":"gpt-synced","name":"GPT Synced"}]}
                """));
        server.start();
        String mockBaseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";

        try {
            LlmPostgresTestSupport.withIsolatedSchema("llm_ctrl_all", ctx -> {
                Instant now = LlmPostgresTestSupport.DEFAULT_NOW;
                AuthContext admin = LlmPostgresTestSupport.seedUserWithActiveSession(
                        ctx.jdbc(), "usr_sa", "ses_sa", UserRole.SUPER_ADMIN, now);
                AuthContext member = LlmPostgresTestSupport.seedUserWithActiveSession(
                        ctx.jdbc(), "usr_m", "ses_m", UserRole.MEMBER, now);
                MockMvc mvc = ctx.mockMvc();

                // 未认证返回 401；普通员工访问供应商管理端返回 403
                mvc.perform(get("/api/v1/models")).andExpect(status().isUnauthorized());
                mvc.perform(get("/api/v1/admin/llm/providers")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, member))
                        .andExpect(status().isForbidden());

                // 1. GET /api/v1/admin/llm/provider-drivers
                mvc.perform(get("/api/v1/admin/llm/provider-drivers")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, admin))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.items.length()").value(3));

                // 2. POST /api/v1/admin/llm/providers
                String provBody = mvc.perform(post("/api/v1/admin/llm/providers")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, admin)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {
                                          "name": "Primary OpenAI",
                                          "driver_key": "standard_openai",
                                          "api_key": "sk-secret-1",
                                          "base_url": "%s",
                                          "auto_sync_models": false
                                        }
                                        """.formatted(mockBaseUrl)))
                        .andExpect(status().isCreated())
                        .andExpect(jsonPath("$.provider.name").value("Primary OpenAI"))
                        .andReturn().getResponse().getContentAsString();
                String provId = JacksonConfig.sharedJsonMapper().readTree(provBody)
                        .get("provider").get("id").asText();

                String disposableProvBody = mvc.perform(post("/api/v1/admin/llm/providers")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, admin)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {
                                          "name": "Disposable Provider",
                                          "driver_key": "standard_openai",
                                          "api_key": "sk-secret-2",
                                          "base_url": "https://api.example.com/v1",
                                          "auto_sync_models": false
                                        }
                                        """))
                        .andExpect(status().isCreated())
                        .andReturn().getResponse().getContentAsString();
                String disposableProvId = JacksonConfig.sharedJsonMapper().readTree(disposableProvBody)
                        .get("provider").get("id").asText();

                // 3. GET /api/v1/admin/llm/providers
                mvc.perform(get("/api/v1/admin/llm/providers")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, admin))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.items.length()").value(2));

                // 4. PATCH /api/v1/admin/llm/providers/{provider_id}
                mvc.perform(patch("/api/v1/admin/llm/providers/" + provId)
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, admin)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"expected_version\":1,\"name\":\"Primary OpenAI v2\"}"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.name").value("Primary OpenAI v2"))
                        .andExpect(jsonPath("$.version").value(2));

                // 5. PUT /api/v1/admin/llm/providers/{provider_id}/enabled
                mvc.perform(put("/api/v1/admin/llm/providers/" + disposableProvId + "/enabled")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, admin)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"enabled\":false}"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.enabled").value(false));

                // 6. POST /api/v1/admin/llm/providers/{provider_id}/sync-models
                mvc.perform(post("/api/v1/admin/llm/providers/" + provId + "/sync-models")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, admin))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.added_count").value(1));

                // 7. DELETE /api/v1/admin/llm/providers/{provider_id}
                mvc.perform(delete("/api/v1/admin/llm/providers/" + disposableProvId)
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, admin))
                        .andExpect(status().isNoContent());

                // 8. POST /api/v1/admin/llm/model-profiles（新契约校验：非法协议返回 422 llm_protocol_invalid）
                mvc.perform(post("/api/v1/admin/llm/model-profiles")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, admin)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {
                                          "provider_id": "%s",
                                          "name": "Bad Proto",
                                          "protocol": "anthropic_messages",
                                          "model": "gpt-bad",
                                          "context_window_tokens": 64000,
                                          "max_output_tokens": 2048
                                        }
                                        """.formatted(provId)))
                        .andExpect(status().isUnprocessableEntity())
                        .andExpect(jsonPath("$.detail").value("llm_protocol_invalid"));

                // 拒绝携带旧版 api_key / base_url 字段
                mvc.perform(post("/api/v1/admin/llm/model-profiles")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, admin)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {
                                          "provider_id": "%s",
                                          "name": "Legacy",
                                          "model": "gpt-legacy",
                                          "api_key": "sk-forbidden",
                                          "context_window_tokens": 64000,
                                          "max_output_tokens": 2048
                                        }
                                        """.formatted(provId)))
                        .andExpect(status().isUnprocessableEntity());

                String createBody1 = mvc.perform(post("/api/v1/admin/llm/model-profiles")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, admin)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {
                                          "provider_id": "%s",
                                          "name": "GPT-4o",
                                          "protocol": "chat_completions",
                                          "model": "gpt-4o",
                                          "context_window_tokens": 128000,
                                          "max_output_tokens": 4096,
                                          "scenario_label": "通用",
                                          "scenario_description": "通用模型",
                                          "supports_vision": true
                                        }
                                        """.formatted(provId)))
                        .andExpect(status().isCreated())
                        .andExpect(jsonPath("$.name").value("GPT-4o"))
                        .andExpect(jsonPath("$.provider_id").value(provId))
                        .andReturn().getResponse().getContentAsString();
                JsonNode p1 = JacksonConfig.sharedJsonMapper().readTree(createBody1);
                String p1Id = p1.get("id").asText();

                String createBody2 = mvc.perform(post("/api/v1/admin/llm/model-profiles")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, admin)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {
                                          "provider_id": "%s",
                                          "name": "Disposable",
                                          "model": "gpt-4o-mini",
                                          "context_window_tokens": 64000,
                                          "max_output_tokens": 2048
                                        }
                                        """.formatted(provId)))
                        .andExpect(status().isCreated())
                        .andReturn().getResponse().getContentAsString();
                String p2Id = JacksonConfig.sharedJsonMapper().readTree(createBody2).get("id").asText();

                // 9. PUT /api/v1/admin/llm/model-profiles/default
                mvc.perform(put("/api/v1/admin/llm/model-profiles/default")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, admin)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"profile_id\":\"" + p1Id + "\"}"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.id").value(p1Id));

                // 10. GET /api/v1/admin/llm/model-profiles（含 provider_id 与 enabled 筛选）
                mvc.perform(get("/api/v1/admin/llm/model-profiles")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, admin)
                                .param("provider_id", provId)
                                .param("enabled", "true"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.default_profile_id").value(p1Id))
                        .andExpect(jsonPath("$.items.length()").value(2));

                // 11. PUT /api/v1/admin/llm/model-profiles/{profile_id}/enabled
                mvc.perform(put("/api/v1/admin/llm/model-profiles/" + p2Id + "/enabled")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, admin)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"enabled\":false}"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.enabled").value(false));

                // 12. PATCH /api/v1/admin/llm/model-profiles/{profile_id}
                mvc.perform(patch("/api/v1/admin/llm/model-profiles/" + p1Id)
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, admin)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"name\":\"GPT-4o Updated\"}"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.name").value("GPT-4o Updated"))
                        .andExpect(jsonPath("$.version").value(2));

                // 13. DELETE /api/v1/admin/llm/model-profiles/{profile_id}
                mvc.perform(delete("/api/v1/admin/llm/model-profiles/" + p2Id)
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, admin))
                        .andExpect(status().isNoContent());

                // 14. GET /api/v1/admin/llm/compression-policy（初始为空）
                mvc.perform(get("/api/v1/admin/llm/compression-policy")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, admin))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.id").doesNotExist());

                // 15. PUT /api/v1/admin/llm/compression-policy
                mvc.perform(put("/api/v1/admin/llm/compression-policy")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, admin)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"compression_model_profile_id\":\"" + p1Id + "\"}"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.compression_model_profile_id").value(p1Id))
                        .andExpect(jsonPath("$.trigger_tokens").value(48000));

                // 16. GET /api/v1/models
                mvc.perform(get("/api/v1/models")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, admin))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.default_model_id").value(p1Id))
                        .andExpect(jsonPath("$.items[0].id").value(p1Id))
                        .andExpect(jsonPath("$.items[0].is_default").value(true));
            });
        } finally {
            server.stop(0);
        }
    }

    private static void sendJson(
            com.sun.net.httpserver.HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
