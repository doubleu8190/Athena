package com.athena.message.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.message.MessagePostgresTestSupport;
import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.enums.ConversationMessageRole;
import com.athena.message.enums.ConversationMessageStatus;
import com.athena.message.enums.ToolResultStatus;
import com.athena.message.model.MessageModels;
import com.athena.message.model.MessageModels.ConversationMessageListResponse;
import com.athena.message.model.MessagePart;
import com.athena.message.model.MessagePart.ArtifactRef;
import com.athena.message.model.MessagePart.FileRefPart;
import com.athena.message.model.MessagePart.OpenAiFunctionCall;
import com.athena.message.model.MessagePart.OpenAiToolCall;
import com.athena.message.model.MessagePart.TextPart;
import com.athena.message.model.MessagePart.ToolCallPart;
import com.athena.message.model.MessagePart.ToolCallsPart;
import com.athena.message.model.MessagePart.ToolResultPart;
import com.athena.message.model.MessagePart.UnknownPart;
import com.athena.web.DomainException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MessageServiceTest {

        private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");

        private static ConversationMessageEntity buildMessage(
                        String id,
                        String sessionId,
                        String runId,
                        long seq,
                        ConversationMessageRole role,
                        String text) {
                ConversationMessageEntity e = new ConversationMessageEntity();
                e.setId(id);
                e.setSessionId(sessionId);
                e.setRunId(runId);
                e.setContextTurnId("turn_" + seq);
                e.setSequence(seq);
                e.setRole(role);
                e.setStatus(ConversationMessageStatus.COMPLETED);
                e.setParts(
                                List.of(
                                                new TextPart(text),
                                                new FileRefPart("f1", "a.txt", "text/plain", 12L),
                                                new ToolCallPart("tc1", "search", Map.of("q", "abc")),
                                                new ToolResultPart(
                                                                "tc1",
                                                                ToolResultStatus.OK,
                                                                "done",
                                                                List.of(
                                                                                new ArtifactRef(
                                                                                                "f2", "out.csv",
                                                                                                "Report", "text/csv",
                                                                                                100L)))));
                e.setMetadata(Map.of("internal", "hidden"));
                e.setCreatedAt(NOW.plusSeconds(seq));
                e.setCompletedAt(NOW.plusSeconds(seq));
                return e;
        }

        @Test
        void listConversation_validatesInputsOffline() {
                MessageService service = new MessageService(null, null);
                assertThatThrownBy(() -> service.listConversation("  ", "u1", null, 10))
                                .isInstanceOf(DomainException.class)
                                .hasMessage("invalid_session_id");
                assertThatThrownBy(() -> service.listConversation("sess_1", "", null, 10))
                                .isInstanceOf(DomainException.class)
                                .hasMessage("invalid_viewer_id");
                assertThatThrownBy(() -> service.listConversation("sess_1", "u1", null, 0))
                                .isInstanceOf(DomainException.class)
                                .hasMessage("invalid_pagination");
                assertThatThrownBy(() -> service.listConversation("sess_1", "u1", 0L, 10))
                                .isInstanceOf(DomainException.class)
                                .hasMessage("invalid_before_sequence");
        }

        @Test
        void listConversation_filtersOwnershipSubagentsAndReturnsReversedChronologicalPage()
                        throws Exception {
                MessagePostgresTestSupport.withIsolatedSchema(
                                "msg_svc",
                                ctx -> {
                                        MessageService service = ctx.createMessageService();
                                        MessagePostgresTestSupport.seedMember(ctx, "u1", NOW);
                                        MessagePostgresTestSupport.seedMember(ctx, "u2", NOW);
                                        MessagePostgresTestSupport.seedModelProfile(ctx, "mp_1", NOW);
                                        MessagePostgresTestSupport.seedSession(ctx, "sess_1", "u1", NOW, null);
                                        MessagePostgresTestSupport.seedSession(ctx, "sess_deleted", "u1", NOW, NOW);

                                        assertThatThrownBy(
                                                        () -> service.listConversation("sess_missing", "u1", null, 10))
                                                        .isInstanceOf(DomainException.class)
                                                        .hasMessage("session_not_found");
                                        assertThatThrownBy(() -> service.listConversation("sess_1", "u2", null, 10))
                                                        .isInstanceOf(DomainException.class)
                                                        .hasMessage("session_not_found");
                                        assertThatThrownBy(
                                                        () -> service.listConversation("sess_deleted", "u1", null, 10))
                                                        .isInstanceOf(DomainException.class)
                                                        .hasMessage("session_not_found");

                                        ctx.transactionTemplate()
                                                        .executeWithoutResult(
                                                                        status -> {
                                                                                MessagePostgresTestSupport.seedRun(
                                                                                                ctx,
                                                                                                "run_1",
                                                                                                "sess_1",
                                                                                                "u1",
                                                                                                "mp_1",
                                                                                                "m1",
                                                                                                "m3",
                                                                                                0,
                                                                                                "completed",
                                                                                                NOW);
                                                                                MessagePostgresTestSupport.seedRun(
                                                                                                ctx,
                                                                                                "run_sub",
                                                                                                "sess_1",
                                                                                                "u1",
                                                                                                "mp_1",
                                                                                                "m_sub",
                                                                                                null,
                                                                                                1,
                                                                                                "completed",
                                                                                                NOW);

                                                                                ctx.conversationMessageMapper()
                                                                                                .insert(
                                                                                                                buildMessage(
                                                                                                                                "m1",
                                                                                                                                "sess_1",
                                                                                                                                "run_1",
                                                                                                                                1L,
                                                                                                                                ConversationMessageRole.USER,
                                                                                                                                "Old"));
                                                                                ctx.conversationMessageMapper()
                                                                                                .insert(
                                                                                                                buildMessage(
                                                                                                                                "m2",
                                                                                                                                "sess_1",
                                                                                                                                "run_1",
                                                                                                                                2L,
                                                                                                                                ConversationMessageRole.USER,
                                                                                                                                "Hello"));
                                                                                ctx.conversationMessageMapper()
                                                                                                .insert(
                                                                                                                buildMessage(
                                                                                                                                "m3",
                                                                                                                                "sess_1",
                                                                                                                                "run_1",
                                                                                                                                3L,
                                                                                                                                ConversationMessageRole.ASSISTANT,
                                                                                                                                "Hi"));
                                                                                ctx.conversationMessageMapper()
                                                                                                .insert(
                                                                                                                buildMessage(
                                                                                                                                "m_sub",
                                                                                                                                "sess_1",
                                                                                                                                "run_sub",
                                                                                                                                4L,
                                                                                                                                ConversationMessageRole.ASSISTANT,
                                                                                                                                "Hidden subagent"));
                                                                                ctx.jdbc()
                                                                                                .update(
                                                                                                                "INSERT INTO run_reasoning_rounds (run_id,"
                                                                                                                                + " round_no, content, created_at)"
                                                                                                                                + " VALUES ('run_1', 1, 'thought',"
                                                                                                                                + " ?)",
                                                                                                                Timestamp.from(NOW));
                                                                        });

                                        ConversationMessageListResponse page1 = service.listConversation("sess_1", "u1",
                                                        null, 2);
                                        assertThat(page1.items()).hasSize(2);
                                        assertThat(page1.items().get(0).sequence()).isEqualTo(2L);
                                        assertThat(page1.items().get(0).hasReasoning()).isFalse();
                                        assertThat(page1.items().get(1).sequence()).isEqualTo(3L);
                                        assertThat(page1.items().get(1).hasReasoning()).isTrue();
                                        assertThat(page1.items().get(0).parts()).hasSize(4);
                                        assertThat(page1.nextBeforeSequence()).isEqualTo(2L);

                                        ConversationMessageListResponse page2 = service.listConversation("sess_1", "u1",
                                                        page1.nextBeforeSequence(), 2);
                                        assertThat(page2.items()).hasSize(1);
                                        assertThat(page2.items().get(0).sequence()).isEqualTo(1L);
                                        assertThat(page2.nextBeforeSequence()).isNull();
                                });
        }

        @Test
        void messageModels_helpersAndInvalidPartsValidation() {
                assertThat(MessageModels.projectParts(null)).isEmpty();
                assertThatThrownBy(() -> MessageModels.projectParts(Collections.singletonList(null)))
                                .isInstanceOf(DomainException.class)
                                .hasMessage("stored_message_invalid");
                assertThatThrownBy(() -> MessageModels.projectParts(List.of(new UnknownPart())))
                                .isInstanceOf(DomainException.class)
                                .hasMessage("stored_message_invalid");
                assertThatThrownBy(() -> MessageModels.projectParts(List.of(new ToolCallsPart(List.of()))))
                                .isInstanceOf(DomainException.class)
                                .hasMessage("stored_message_invalid");
                assertThatThrownBy(() -> MessageModels.projectParts(List.of(new TextPart(null))))
                                .isInstanceOf(DomainException.class)
                                .hasMessage("stored_message_invalid");
                assertThatThrownBy(
                                () -> MessageModels.projectParts(
                                                List.of(
                                                                new ToolResultPart(
                                                                                "tc1",
                                                                                ToolResultStatus.OK,
                                                                                null,
                                                                                List.of(
                                                                                                new ArtifactRef(
                                                                                                                "f1",
                                                                                                                "a",
                                                                                                                null,
                                                                                                                "t",
                                                                                                                -1L))))))
                                .isInstanceOf(DomainException.class)
                                .hasMessage("stored_message_invalid");

                List<MessagePart> parts = List.of(
                                new TextPart("Line 1"),
                                new TextPart("Line 2"),
                                new ToolCallsPart(
                                                List.of(
                                                                new OpenAiToolCall(
                                                                                "call_1",
                                                                                "function",
                                                                                new OpenAiFunctionCall(null,
                                                                                                "{\"k\":1}")))));
                assertThat(MessageModels.extractText(parts)).isEqualTo("Line 1\nLine 2");
                assertThat(MessageModels.extractText(null)).isEmpty();
                assertThat(MessageModels.extractToolCalls(parts)).hasSize(1);
                assertThat(MessageModels.extractToolCalls(null)).isEmpty();
                assertThat(MessageModels.findToolCallArgumentsJson(parts, "call_1")).isEqualTo("{\"k\":1}");
                assertThat(MessageModels.findToolCallArgumentsJson(parts, "missing")).isNull();
                assertThat(MessageModels.findToolCallArgumentsJson(null, "call_1")).isNull();
        }
}
