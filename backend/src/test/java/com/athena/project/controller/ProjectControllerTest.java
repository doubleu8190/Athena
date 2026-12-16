package com.athena.project.controller;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.project.ProjectPostgresTestSupport;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.athena.web.GlobalExceptionHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class ProjectControllerTest {

    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void crudAndDetachSessionsConflictOnRealPostgres() throws Exception {
        ProjectPostgresTestSupport.withIsolatedSchema(
                "proj_ctrl",
                NOW,
                pg -> {
                    AuthContext ctx =
                            ProjectPostgresTestSupport.seedMember(pg, "usr_m1", NOW);

                    ObjectMapper mapper = new ObjectMapper();
                    mapper.findAndRegisterModules();
                    mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
                    mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

                    ProjectController controller = new ProjectController(pg.projectService());
                    MockMvc mvc =
                            MockMvcBuilders.standaloneSetup(controller)
                                    .setControllerAdvice(new GlobalExceptionHandler())
                                    .setMessageConverters(
                                            new MappingJackson2HttpMessageConverter(mapper))
                                    .build();

                    MvcResult createResult =
                            mvc.perform(
                                            post("/api/v1/projects")
                                                    .requestAttr(
                                                            AuthPrecheckFilter
                                                                    .PRE_AUTH_CONTEXT_ATTR,
                                                            ctx)
                                                    .contentType(MediaType.APPLICATION_JSON)
                                                    .content(
                                                            "{\"name\":\"财务分析\","
                                                                    + "\"description\":\"季度报表空间\","
                                                                    + "\"instructions\":\"请使用中文输出\","
                                                                    + "\"default_skill_ids\":"
                                                                    + "[\"skill_1\"]}"))
                                    .andExpect(status().isCreated())
                                    .andExpect(jsonPath("$.default_skill_ids[0]").value("skill_1"))
                                    .andReturn();
                    JsonNode createdJson =
                            mapper.readTree(createResult.getResponse().getContentAsString());
                    String projectId = createdJson.get("id").asText();
                    String location =
                            createResult.getResponse().getHeader(HttpHeaders.LOCATION);
                    org.assertj.core.api.Assertions.assertThat(location)
                            .isEqualTo("/api/v1/projects/" + projectId);

                    mvc.perform(
                                    get("/api/v1/projects")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.total").value(1))
                            .andExpect(jsonPath("$.page_size").value(20))
                            .andExpect(jsonPath("$.items[0].name").value("财务分析"));

                    mvc.perform(
                                    get("/api/v1/projects/" + projectId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.id").value(projectId));

                    mvc.perform(
                                    patch("/api/v1/projects/" + projectId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                            .contentType(MediaType.APPLICATION_JSON)
                                            .content(
                                                    "{\"name\":\"财务分析2\","
                                                            + "\"description\":null,"
                                                            + "\"default_skill_ids\":[]}"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.name").value("财务分析2"))
                            .andExpect(jsonPath("$.default_skill_ids").isEmpty());

                    ProjectPostgresTestSupport.seedSession(
                            pg, "sess_ctrl_1", "usr_m1", projectId, NOW);

                    mvc.perform(
                                    delete("/api/v1/projects/" + projectId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                            .andExpect(status().isConflict())
                            .andExpect(jsonPath("$.detail").value("project_has_sessions"));

                    mvc.perform(
                                    delete("/api/v1/projects/" + projectId + "?detach_sessions=true")
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                            .andExpect(status().isNoContent());

                    mvc.perform(
                                    get("/api/v1/projects/" + projectId)
                                            .requestAttr(
                                                    AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                            .andExpect(status().isNotFound())
                            .andExpect(jsonPath("$.detail").value("project_not_found"));
                });
    }
}
