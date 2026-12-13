package com.athena.subagent.controller;




import com.athena.access.enums.VisibilityScope;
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

import com.athena.security.model.AuthContext;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthUser;
import com.athena.security.enums.UserRole;
import com.athena.subagent.model.SubagentModels.SubagentAvailableToolsResponse;
import com.athena.subagent.model.SubagentModels.SubagentListResponse;
import com.athena.subagent.model.SubagentModels.SubagentResponse;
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
import com.athena.subagent.service.SubagentService;

class SubagentControllerTest {

    private SubagentService subagentService;
    private MockMvc mvc;
    private AuthContext adminAuth;
    private final Instant now = Instant.parse("2026-06-01T00:00:00Z");

    @BeforeEach
    void setUp() {
        subagentService = mock(SubagentService.class);
        ObjectMapper mapper = new ObjectMapper();
        mapper.findAndRegisterModules();
        mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

        mvc =
                MockMvcBuilders.standaloneSetup(new SubagentController(subagentService))
                        .setControllerAdvice(new GlobalExceptionHandler())
                        .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                        .build();

        adminAuth =
                new AuthContext(
                        new AuthUser(
                                "usr_admin",
                                "admin@athena.local",
                                "超管",
                                UserStatus.ACTIVE,
                                UserRole.SUPER_ADMIN,
                                AuthProvider.LOCAL,
                                null,
                                null,
                                now,
                                now),
                        "sess_1");
    }

    @Test
    void allSevenSubagentAdminEndpointsRouteCorrectly() throws Exception {
        SubagentResponse item =
                new SubagentResponse(
                        "sub_1",
                        "code-reviewer",
                        "代码审查",
                        "审查代码",
                        "严格检查",
                        null,
                        List.of("builtin_knowledge_search"),
                        true,
                        VisibilityScope.COMPANY,
                        null,
                        List.of(),
                        10,
                        120,
                        1,
                        "usr_admin",
                        now,
                        now);

        when(subagentService.listSubagents(any(), eq(0), eq(20), eq(null)))
                .thenReturn(new SubagentListResponse(List.of(item), 1, 0, 20));
        mvc.perform(
                        get("/api/v1/admin/subagents")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].slug").value("code-reviewer"));

        when(subagentService.listAvailableTools(any()))
                .thenReturn(new SubagentAvailableToolsResponse(List.of()));
        mvc.perform(
                        get("/api/v1/admin/subagents/available-tools")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, adminAuth))
                .andExpect(status().isOk());

        when(subagentService.createSubagent(any(), any())).thenReturn(item);
        mvc.perform(
                        post("/api/v1/admin/subagents")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, adminAuth)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                                        {
                                          "slug": "code-reviewer",
                                          "name": "代码审查",
                                          "description": "审查代码",
                                          "system_prompt": "严格检查"
                                        }
                                        """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value("sub_1"));

        when(subagentService.getSubagent(any(), eq("sub_1"))).thenReturn(item);
        mvc.perform(
                        get("/api/v1/admin/subagents/sub_1")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, adminAuth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.slug").value("code-reviewer"));

        when(subagentService.updateSubagent(any(), eq("sub_1"), any())).thenReturn(item);
        mvc.perform(
                        patch("/api/v1/admin/subagents/sub_1")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, adminAuth)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"version\":1,\"name\":\"新名称\"}"))
                .andExpect(status().isOk());

        when(subagentService.setSubagentEnabled(any(), eq("sub_1"), any())).thenReturn(item);
        mvc.perform(
                        put("/api/v1/admin/subagents/sub_1/enabled")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, adminAuth)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"enabled\":false}"))
                .andExpect(status().isOk());

        mvc.perform(
                        delete("/api/v1/admin/subagents/sub_1")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, adminAuth))
                .andExpect(status().isNoContent());
        verify(subagentService).deleteSubagent(any(), eq("sub_1"));
    }
}
