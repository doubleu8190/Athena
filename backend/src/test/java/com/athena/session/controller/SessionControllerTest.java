package com.athena.session.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.athena.session.SessionPostgresTestSupport;
import com.athena.session.service.SessionService;
import com.athena.web.GlobalExceptionHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class SessionControllerTest {

    private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

    @Test
    void crudSearchAndActiveRunConflict() throws Exception {
        SessionPostgresTestSupport.withIsolatedSchema(
                "sess_ctrl",
                NOW,
                pg -> {
                    AuthContext ctx = SessionPostgresTestSupport.seedMember(pg, "usr_m1", NOW);
                    SessionPostgresTestSupport.seedProject(pg, "proj_1", "usr_m1", "Proj 1", NOW);

                    SessionService sessionService = pg.sessionService();
                    assertThat(AopUtils.isAopProxy(sessionService)).isTrue();
                    ObjectMapper mapper = new ObjectMapper();
                    mapper.findAndRegisterModules();
                    mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
                    mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

                    SessionController controller = new SessionController(sessionService);
                    MockMvc mvc =
                            MockMvcBuilders.standaloneSetup(controller)
                                    .setControllerAdvice(new GlobalExceptionHandler())
                                    .setMessageConverters(
                                            new MappingJackson2HttpMessageConverter(mapper))
                                    .build();

                    MvcResult createResult =
                            mvc.perform(
                                            post("/api/v1/sessions")
                                                    .requestAttr(
                                                            AuthPrecheckFilter
                                                                    .PRE_AUTH_CONTEXT_ATTR,
                                                            ctx)
                                                    .contentType(MediaType.APPLICATION_JSON)
                                                    .content(
                                                            "{\"title\":\"日常对话\","
                                                                    + "\"project_id\":\"proj_1\"}"))
                                    .andExpect(status().isCreated())
                                    .andExpect(jsonPath("$.project_id").value("proj_1"))
                                    .andReturn();
                    String sessionId =
                            mapper.readTree(createResult.getResponse().getContentAsString())
                                    .get("id")
                                    .asText();
                    assertThat(createResult.getResponse().getHeader(HttpHeaders.LOCATION))
                            .isEqualTo("/api/v1/sessions/" + sessionId);

                    mvc.perform(
                                    get("/api/v1/sessions?project_id=proj_1&q=日常")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.total").value(1))
                            .andExpect(jsonPath("$.items[0].title").value("日常对话"));

                    mvc.perform(
                                    get("/api/v1/sessions/" + sessionId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.id").value(sessionId));

                    mvc.perform(
                                    patch("/api/v1/sessions/" + sessionId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content("{\"title\":\"手工标题\",\"project_id\":null}"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.title").value("手工标题"));

                    SessionPostgresTestSupport.seedActiveRun(
                            pg, "run_active", sessionId, "usr_m1", NOW);
                    mvc.perform(
                                    delete("/api/v1/sessions/" + sessionId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                            .andExpect(status().isConflict())
                            .andExpect(jsonPath("$.detail").value("session_has_active_run"));

                    pg.jdbc()
                            .update("UPDATE graph_runs SET status = 'COMPLETED' WHERE id = 'run_active'");
                    mvc.perform(
                                    delete("/api/v1/sessions/" + sessionId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                            .andExpect(status().isNoContent());
                });
    }
}
