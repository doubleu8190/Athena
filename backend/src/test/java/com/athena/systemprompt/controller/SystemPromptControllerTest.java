package com.athena.systemprompt.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.athena.systemprompt.SystemPromptPostgresTestSupport;
import com.athena.systemprompt.service.SystemPromptService;
import com.athena.web.GlobalExceptionHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class SystemPromptControllerTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    @Test
    void getListSaveRestoreAndCasConflict() throws Exception {
        SystemPromptPostgresTestSupport.withIsolatedSchema(
                "sysprompt_ctrl",
                NOW,
                pg -> {
                    SystemPromptService service = pg.service();
                    assertThat(AopUtils.isAopProxy(service)).isTrue();
                    AuthContext ctx = SystemPromptPostgresTestSupport.seedSuperAdmin(
                            pg, "usr_sa", "ses_sa", NOW);

                    ObjectMapper mapper = new ObjectMapper();
                    mapper.findAndRegisterModules();
                    mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
                    mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

                    SystemPromptController controller = new SystemPromptController(service);
                    MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
                            .setControllerAdvice(new GlobalExceptionHandler())
                            .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                            .build();

                    MvcResult currentResult = mvc.perform(
                                    get("/api/v1/admin/system-prompts/main")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.id").value("sysprompt_main_initial"))
                            .andExpect(jsonPath("$.content").isNotEmpty())
                            .andReturn();
                    JsonNode initialJson =
                            mapper.readTree(currentResult.getResponse().getContentAsString());
                    String initialId = initialJson.get("id").asText();
                    String initialContent = initialJson.get("content").asText();

                    mvc.perform(
                                    get("/api/v1/admin/system-prompts/main/versions")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.total").value(1))
                            .andExpect(jsonPath("$.page").value(1))
                            .andExpect(jsonPath("$.page_size").value(20))
                            .andExpect(jsonPath("$.items[0].id").value(initialId))
                            .andExpect(jsonPath("$.items[0].content").doesNotExist());

                    mvc.perform(
                                    get("/api/v1/admin/system-prompts/main/versions/" + initialId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.content").value(initialContent));

                    MvcResult saveResult = mvc.perform(
                                    post("/api/v1/admin/system-prompts/main/versions")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(
                                                    "{\"content\":\"新提示词\","
                                                            + "\"expected_current_version_id\":\""
                                                            + initialId
                                                            + "\"}"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.content").value("新提示词"))
                            .andReturn();
                    String v2Id = mapper.readTree(saveResult.getResponse().getContentAsString())
                            .get("id")
                            .asText();

                    mvc.perform(
                                    post("/api/v1/admin/system-prompts/main/restore")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(
                                                    "{\"source_version_id\":\""
                                                            + initialId
                                                            + "\",\"expected_current_version_id\":\""
                                                            + v2Id
                                                            + "\"}"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.content").value(initialContent))
                            .andExpect(jsonPath("$.restored_from_version_id").value(initialId));

                    mvc.perform(
                                    post("/api/v1/admin/system-prompts/main/versions")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(
                                                    "{\"content\":\"新内容\","
                                                            + "\"expected_current_version_id\":\"stale\"}"))
                            .andExpect(status().isConflict())
                            .andExpect(jsonPath("$.detail").value("system_prompt_version_conflict"));

                    mvc.perform(
                                    get("/api/v1/admin/system-prompts/compression")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                            .andExpect(status().isUnprocessableEntity())
                            .andExpect(jsonPath("$.detail").value("system_prompt_invalid"));
                });
    }
}
