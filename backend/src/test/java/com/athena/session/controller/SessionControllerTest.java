package com.athena.session.controller;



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

import com.athena.security.model.AuthContext;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthUser;
import com.athena.security.enums.UserRole;
import com.athena.session.model.SessionModels.SessionListResponse;
import com.athena.session.model.SessionModels.SessionResponse;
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
import com.athena.session.service.SessionService;

class SessionControllerTest {

    private SessionService sessionService;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        sessionService = mock(SessionService.class);

        ObjectMapper mapper = new ObjectMapper();
        mapper.findAndRegisterModules();
        mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

        SessionController controller = new SessionController(sessionService);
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
    void crudSearchAndActiveRunConflict() throws Exception {
        AuthContext ctx = memberContext();
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        SessionResponse session = new SessionResponse("sess_1", "日常对话", "proj_1", now, now);

        when(sessionService.create(eq("usr_m1"), any())).thenReturn(session);
        mvc.perform(
                        post("/api/v1/sessions")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"title\":\"日常对话\",\"project_id\":\"proj_1\"}"))
                .andExpect(status().isCreated())
                .andExpect(header().string(HttpHeaders.LOCATION, "/api/v1/sessions/sess_1"))
                .andExpect(jsonPath("$.project_id").value("proj_1"));

        when(sessionService.list("usr_m1", 1, 20, "proj_1", false, "日常"))
                .thenReturn(new SessionListResponse(List.of(session), 1, 1, 20));
        mvc.perform(
                        get("/api/v1/sessions?project_id=proj_1&q=日常")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].title").value("日常对话"));

        when(sessionService.get("usr_m1", "sess_1")).thenReturn(session);
        mvc.perform(
                        get("/api/v1/sessions/sess_1")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("sess_1"));

        when(sessionService.update(eq("usr_m1"), eq("sess_1"), any()))
                .thenReturn(new SessionResponse("sess_1", "手工标题", null, now, now));
        mvc.perform(
                        patch("/api/v1/sessions/sess_1")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"title\":\"手工标题\",\"project_id\":null}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("手工标题"));

        doThrow(new DomainException(HttpStatus.CONFLICT, "session_has_active_run"))
                .when(sessionService)
                .delete("usr_m1", "sess_1");
        mvc.perform(
                        delete("/api/v1/sessions/sess_1")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("session_has_active_run"));

        mvc.perform(
                        delete("/api/v1/sessions/sess_2")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isNoContent());
        verify(sessionService).delete("usr_m1", "sess_2");
    }
}
