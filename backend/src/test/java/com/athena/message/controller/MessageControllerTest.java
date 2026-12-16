package com.athena.message.controller;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.athena.message.MessagePostgresTestSupport;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.enums.ConversationMessageRole;
import com.athena.message.enums.ConversationMessageStatus;
import com.athena.message.model.MessagePart.FileRefPart;
import com.athena.message.model.MessagePart.TextPart;
import com.athena.message.service.MessageService;
import com.athena.security.filter.AuthPrecheckFilter;
import com.athena.security.model.AuthContext;
import com.athena.web.GlobalExceptionHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class MessageControllerTest {

        private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

        @Test
        void listConversationMessagesAndNotFound() throws Exception {
                MessagePostgresTestSupport.withIsolatedSchema(
                                "msg_ctrl",
                                pg -> {
                                        AuthContext ctx = MessagePostgresTestSupport.seedMember(pg, "usr_m1", NOW);
                                        MessagePostgresTestSupport.seedModelProfile(pg, "mp_1", NOW);
                                        MessagePostgresTestSupport.seedSession(pg, "sess_1", "usr_m1", NOW, null);

                                        pg.transactionTemplate()
                                                        .executeWithoutResult(
                                                                        status -> {
                                                                                MessagePostgresTestSupport.seedRun(
                                                                                                pg,
                                                                                                "run_1",
                                                                                                "sess_1",
                                                                                                "usr_m1",
                                                                                                "mp_1",
                                                                                                "msg_1",
                                                                                                null,
                                                                                                0,
                                                                                                "completed",
                                                                                                NOW);

                                                                                ConversationMessageEntity msg1 = new ConversationMessageEntity();
                                                                                msg1.setId("msg_1");
                                                                                msg1.setSessionId("sess_1");
                                                                                msg1.setRunId("run_1");
                                                                                msg1.setContextTurnId("turn_1");
                                                                                msg1.setSequence(1L);
                                                                                msg1.setRole(ConversationMessageRole.USER);
                                                                                msg1.setStatus(ConversationMessageStatus.COMPLETED);
                                                                                msg1.setParts(
                                                                                                List.of(
                                                                                                                new TextPart("请分析这份文件"),
                                                                                                                new FileRefPart(
                                                                                                                                "file_1",
                                                                                                                                "report.pdf",
                                                                                                                                "application/pdf",
                                                                                                                                1024L)));
                                                                                msg1.setMetadata(Map.of());
                                                                                msg1.setCreatedAt(NOW);
                                                                                msg1.setCompletedAt(NOW);
                                                                                pg.conversationMessageMapper()
                                                                                                .insert(msg1);

                                                                                ConversationMessageEntity msg2 = new ConversationMessageEntity();
                                                                                msg2.setId("msg_2");
                                                                                msg2.setSessionId("sess_1");
                                                                                msg2.setRunId("run_1");
                                                                                msg2.setContextTurnId("turn_2");
                                                                                msg2.setSequence(2L);
                                                                                msg2.setRole(ConversationMessageRole.ASSISTANT);
                                                                                msg2.setStatus(ConversationMessageStatus.COMPLETED);
                                                                                msg2.setParts(List.of(
                                                                                                new TextPart("分析完成")));
                                                                                msg2.setMetadata(Map.of());
                                                                                msg2.setCreatedAt(NOW.plusSeconds(1));
                                                                                msg2.setCompletedAt(NOW.plusSeconds(1));
                                                                                pg.conversationMessageMapper()
                                                                                                .insert(msg2);
                                                                        });

                                        MessageService messageService = pg.createMessageService();
                                        ObjectMapper mapper = new ObjectMapper();
                                        mapper.findAndRegisterModules();
                                        mapper.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE);
                                        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

                                        MessageController controller = new MessageController(messageService);
                                        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
                                                        .setControllerAdvice(new GlobalExceptionHandler())
                                                        .setMessageConverters(
                                                                        new MappingJackson2HttpMessageConverter(mapper))
                                                        .build();

                                        mvc.perform(
                                                        get("/api/v1/sessions/sess_1/messages?before_sequence=5&limit=1")
                                                                        .requestAttr(
                                                                                        AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                                                        ctx))
                                                        .andExpect(status().isOk())
                                                        .andExpect(jsonPath("$.next_before_sequence").value(2))
                                                        .andExpect(jsonPath("$.items[0].id").value("msg_2"));

                                        mvc.perform(
                                                        get("/api/v1/sessions/sess_1/messages?before_sequence=2&limit=20")
                                                                        .requestAttr(
                                                                                        AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                                                        ctx))
                                                        .andExpect(status().isOk())
                                                        .andExpect(jsonPath("$.items[0].id").value("msg_1"))
                                                        .andExpect(jsonPath("$.items[0].parts[1].file_id")
                                                                        .value("file_1"));

                                        mvc.perform(
                                                        get("/api/v1/sessions/sess_missing/messages")
                                                                        .requestAttr(
                                                                                        AuthPrecheckFilter.PRE_AUTH_CONTEXT_ATTR,
                                                                                        ctx))
                                                        .andExpect(status().isNotFound())
                                                        .andExpect(jsonPath("$.detail").value("session_not_found"));
                                });
        }
}
