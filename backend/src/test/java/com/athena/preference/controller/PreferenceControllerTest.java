package com.athena.preference.controller;



import com.athena.org.enums.UserStatus;
import com.athena.org.enums.AuthProvider;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.memory.model.MemoryModels.SaveMemoryOutcome;
import com.athena.memory.enums.SaveMemoryStatus;
import com.athena.memory.service.MemoryService;
import com.athena.preference.model.PreferenceModels.UserMemoryListResponse;
import com.athena.preference.model.PreferenceModels.UserMemoryResponse;
import com.athena.preference.model.PreferenceModels.UserWorkProfileResponse;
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
import com.athena.preference.enums.UserMemorySource;
import com.athena.preference.service.PreferenceService;

class PreferenceControllerTest {

    private PreferenceService preferenceService;
    private MemoryService memoryService;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        preferenceService = mock(PreferenceService.class);
        memoryService = mock(MemoryService.class);

        ObjectMapper mapper = new ObjectMapper();
        mapper.findAndRegisterModules();
        mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

        PreferenceController controller = new PreferenceController(preferenceService, memoryService);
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
    void getAndUpdatePreferences() throws Exception {
        AuthContext ctx = memberContext();
        Instant now = Instant.parse("2026-01-01T00:00:00Z");

        when(preferenceService.getPreferences("usr_m1"))
                .thenReturn(new UserWorkProfileResponse("", true, null));

        mvc.perform(
                        get("/api/v1/me/preferences")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.custom_instructions").value(""))
                .andExpect(jsonPath("$.memory_enabled").value(true));

        when(preferenceService.updatePreferences("usr_m1", "请使用中文回答", false))
                .thenReturn(new UserWorkProfileResponse("请使用中文回答", false, now));

        mvc.perform(
                        put("/api/v1/me/preferences")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"custom_instructions\":\"请使用中文回答\",\"memory_enabled\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.custom_instructions").value("请使用中文回答"))
                .andExpect(jsonPath("$.memory_enabled").value(false));
    }

    @Test
    void memoriesCrudAndQuotaLimitError() throws Exception {
        AuthContext ctx = memberContext();
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        UserMemoryResponse mem = new UserMemoryResponse(
                "umem_1", "偏好简洁要点式输出", UserMemorySource.MANUAL, now, now);

        when(memoryService.listMemories("usr_m1", null, null, null, null, null, null, null))
                .thenReturn(new UserMemoryListResponse(List.of(mem), 1, 50));

        mvc.perform(
                        get("/api/v1/me/memories")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.limit").value(50))
                .andExpect(jsonPath("$.items[0].id").value("umem_1"));

        when(memoryService.saveMemory(
                        "usr_m1",
                        "偏好简洁要点式输出",
                        null,
                        null,
                        null,
                        null,
                        UserMemorySource.MANUAL,
                        null))
                .thenReturn(new SaveMemoryOutcome(SaveMemoryStatus.CREATED, mem));

        mvc.perform(
                        post("/api/v1/me/memories")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"content\":\"偏好简洁要点式输出\"}"))
                .andExpect(status().isCreated())
                .andExpect(header().string(HttpHeaders.LOCATION, "/api/v1/me/memories/umem_1"))
                .andExpect(jsonPath("$.source").value("manual"));

        when(memoryService.saveMemory(
                        "usr_m1",
                        "第51条",
                        null,
                        null,
                        null,
                        null,
                        UserMemorySource.MANUAL,
                        null))
                .thenThrow(new DomainException(HttpStatus.CONFLICT, "user_memory_limit_reached"));

        mvc.perform(
                        post("/api/v1/me/memories")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"content\":\"第51条\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("user_memory_limit_reached"));

        when(memoryService.updateMemory("usr_m1", "umem_1", "更新后的记忆", null, null))
                .thenReturn(new UserMemoryResponse("umem_1", "更新后的记忆", UserMemorySource.MANUAL, now, now));

        mvc.perform(
                        patch("/api/v1/me/memories/umem_1")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"content\":\"更新后的记忆\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content").value("更新后的记忆"));

        mvc.perform(
                        delete("/api/v1/me/memories/umem_1")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isNoContent());
        verify(memoryService).deleteMemory("usr_m1", "umem_1");

        doThrow(new DomainException(HttpStatus.NOT_FOUND, "user_memory_not_found"))
                .when(memoryService)
                .deleteMemory("usr_m1", "umem_missing");

        mvc.perform(
                        delete("/api/v1/me/memories/umem_missing")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("user_memory_not_found"));
    }
}
