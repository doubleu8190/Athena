package com.athena.message.controller;



import com.athena.org.enums.UserStatus;
import com.athena.org.enums.AuthProvider;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.message.enums.ConversationMessageRole;
import com.athena.message.enums.ConversationMessageStatus;
import com.athena.message.model.MessageModels.ConversationMessageListResponse;
import com.athena.message.model.MessageModels.ConversationMessageResponse;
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
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import com.athena.message.service.MessageService;

class MessageControllerTest {

    private MessageService messageService;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        messageService = mock(MessageService.class);

        ObjectMapper mapper = new ObjectMapper();
        mapper.findAndRegisterModules();
        mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

        MessageController controller = new MessageController(messageService);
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
    void listConversationMessagesAndNotFound() throws Exception {
        AuthContext ctx = memberContext();
        Instant now = Instant.parse("2026-01-01T00:00:00Z");

        ConversationMessageResponse msg = new ConversationMessageResponse(
                "msg_1",
                "sess_1",
                ConversationMessageRole.USER,
                ConversationMessageStatus.COMPLETED,
                1L,
                List.of(
                        Map.of("type", "text", "text", "请分析这份文件"),
                        Map.of(
                                "type", "file_ref",
                                "file_id", "file_1",
                                "filename", "report.pdf",
                                "mime_type", "application/pdf",
                                "size_bytes", 1024L)),
                null,
                "run_1",
                now,
                now,
                false);

        when(messageService.listConversation("sess_1", "usr_m1", 5L, 20))
                .thenReturn(new ConversationMessageListResponse(List.of(msg), 1L));

        mvc.perform(
                        get("/api/v1/sessions/sess_1/messages?before_sequence=5&limit=20")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.next_before_sequence").value(1))
                .andExpect(jsonPath("$.items[0].id").value("msg_1"))
                .andExpect(jsonPath("$.items[0].parts[1].file_id").value("file_1"));

        when(messageService.listConversation("sess_missing", "usr_m1", null, 20))
                .thenThrow(new DomainException(HttpStatus.NOT_FOUND, "session_not_found"));

        mvc.perform(
                        get("/api/v1/sessions/sess_missing/messages")
                                .requestAttr(AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR, ctx))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("session_not_found"));
    }
}
