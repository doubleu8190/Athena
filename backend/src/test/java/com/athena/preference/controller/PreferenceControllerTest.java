package com.athena.preference.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.preference.PreferencePostgresTestSupport;
import com.athena.preference.service.PreferenceService;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.athena.web.GlobalExceptionHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class PreferenceControllerTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    @Test
    void getAndUpdatePreferences() throws Exception {
        PreferencePostgresTestSupport.withIsolatedSchema(
                "pref_ctrl",
                NOW,
                pg -> {
                    PreferenceService preferenceService = pg.preferenceService();
                    assertThat(AopUtils.isAopProxy(preferenceService)).isTrue();
                    AuthContext ctx =
                            PreferencePostgresTestSupport.seedMember(pg, "usr_m1", NOW);

                    ObjectMapper mapper = new ObjectMapper();
                    mapper.findAndRegisterModules();
                    mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
                    mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

                    PreferenceController controller = new PreferenceController(preferenceService);
                    MockMvc mvc =
                            MockMvcBuilders.standaloneSetup(controller)
                                    .setControllerAdvice(new GlobalExceptionHandler())
                                    .setMessageConverters(
                                            new MappingJackson2HttpMessageConverter(mapper))
                                    .build();

                    mvc.perform(
                                    get("/api/v1/me/preferences")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.custom_instructions").value(""))
                            .andExpect(jsonPath("$.memory_enabled").value(true));

                    mvc.perform(
                                    put("/api/v1/me/preferences")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(
                                                    "{\"custom_instructions\":\"请使用中文回答\","
                                                            + "\"memory_enabled\":false}"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.custom_instructions").value("请使用中文回答"))
                            .andExpect(jsonPath("$.memory_enabled").value(false));

                    mvc.perform(
                                    get("/api/v1/me/preferences")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.custom_instructions").value("请使用中文回答"))
                            .andExpect(jsonPath("$.memory_enabled").value(false));
                });
    }
}
