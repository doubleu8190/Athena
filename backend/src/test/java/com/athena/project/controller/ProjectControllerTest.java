package com.athena.project.controller;



import com.athena.org.enums.UserStatus;
import com.athena.org.enums.AuthProvider;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.project.model.ProjectModels.ProjectListResponse;
import com.athena.project.model.ProjectModels.ProjectResponse;
import com.athena.security.model.AuthContext;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthUser;
import com.athena.security.enums.UserRole;
import com.athena.web.DomainException;
import com.athena.web.GlobalExceptionHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import com.athena.project.service.ProjectService;

class ProjectControllerTest {

    private ProjectService projectService;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        projectService = mock(ProjectService.class);

        ObjectMapper mapper = new ObjectMapper();
        mapper.findAndRegisterModules();
        mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

        ProjectController controller = new ProjectController(projectService);
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .build();
    }

    private static AuthContext memberContext() {
        return new AuthContext(
                new AuthUser(
                        "usr_m1",
                        "m1@corp.com",
                        "Member",
                        UserStatus.ACTIVE,
                        UserRole.MEMBER,
                        AuthProvider.LOCAL,
                        null,
                        null,
                        Instant.now(),
                        Instant.now()),
                "ses_m1");
    }

    @Test
    void crudAndDetachSessionsConflict() throws Exception {
        AuthContext ctx = memberContext();
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        ProjectResponse project = new ProjectResponse(
                "proj_1",
                "财务分析",
                "季度报表空间",
                "请使用中文输出",
                List.of("skill_1"),
                now,
                now);

        when(projectService.create(eq("usr_m1"), any())).thenReturn(project);
        mvc.perform(
                        post("/api/v1/projects")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        "{\"name\":\"财务分析\",\"description\":\"季度报表空间\","
                                                + "\"instructions\":\"请使用中文输出\","
                                                + "\"default_skill_ids\":[\"skill_1\"]}"))
                .andExpect(status().isCreated())
                .andExpect(header().string(HttpHeaders.LOCATION, "/api/v1/projects/proj_1"))
                .andExpect(jsonPath("$.id").value("proj_1"))
                .andExpect(jsonPath("$.default_skill_ids[0]").value("skill_1"));

        when(projectService.list("usr_m1", 1, 20))
                .thenReturn(new ProjectListResponse(List.of(project), 1, 1, 20));
        mvc.perform(
                        get("/api/v1/projects")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.page_size").value(20))
                .andExpect(jsonPath("$.items[0].name").value("财务分析"));

        when(projectService.get("usr_m1", "proj_1")).thenReturn(project);
        mvc.perform(
                        get("/api/v1/projects/proj_1")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("proj_1"));

        when(projectService.update(eq("usr_m1"), eq("proj_1"), any()))
                .thenReturn(
                        new ProjectResponse(
                                "proj_1", "财务分析2", null, "请使用中文输出", List.of(), now, now));
        mvc.perform(
                        patch("/api/v1/projects/proj_1")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"name\":\"财务分析2\",\"description\":null,\"default_skill_ids\":[]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("财务分析2"));

        doThrow(new DomainException(HttpStatus.CONFLICT, "project_has_sessions"))
                .when(projectService)
                .delete("usr_m1", "proj_1", false);
        mvc.perform(
                        delete("/api/v1/projects/proj_1")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("project_has_sessions"));

        mvc.perform(
                        delete("/api/v1/projects/proj_1?detach_sessions=true")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isNoContent());
        verify(projectService).delete("usr_m1", "proj_1", true);
    }
}
