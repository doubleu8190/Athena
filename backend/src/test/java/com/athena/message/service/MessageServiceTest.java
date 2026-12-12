package com.athena.message.service;

import com.athena.message.enums.ToolResultStatus;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.enums.ConversationMessageRole;
import com.athena.message.enums.ConversationMessageStatus;
import com.athena.message.mapper.ConversationMessageMapper;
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
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.web.DomainException;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class MessageServiceTest {

    private ConversationMessageMapper messageMapper;
    private SessionMapper sessionMapper;
    private MessageService service;

    @BeforeEach
    void setUp() {
        messageMapper = mock(ConversationMessageMapper.class);
        sessionMapper = mock(SessionMapper.class);
        service = new MessageService(messageMapper, sessionMapper);
    }

    private static ConversationMessageEntity msg(
            String id, long seq, ConversationMessageRole role, String text) {
        ConversationMessageEntity e = new ConversationMessageEntity();
        e.setId(id);
        e.setSessionId("sess_1");
        e.setRunId("run_1");
        e.setSequence(seq);
        e.setRole(role);
        e.setStatus(ConversationMessageStatus.COMPLETED);
        e.setHasReasoning(true);
        e.setParts(List.of(
                new TextPart(text),
                new FileRefPart("f1", "a.txt", "text/plain", 12L),
                new ToolCallPart("tc1", "search", Map.of("q", "abc")),
                new ToolResultPart(
                        "tc1",
                        ToolResultStatus.OK,
                        "done",
                        List.of(new ArtifactRef("f2", "out.csv", "Report", "text/csv", 100L)))));
        e.setMetadata(Map.of("internal", "hidden"));
        e.setCreatedAt(Instant.parse("2026-12-05T10:00:00Z"));
        return e;
    }

    @Test
    void listConversation_validatesInputsAndReturnsReversedChronologicalPage() {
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

        when(sessionMapper.selectOne(any())).thenReturn(null);
        assertThatThrownBy(() -> service.listConversation("sess_1", "u1", null, 10))
                .isInstanceOf(DomainException.class)
                .hasMessage("session_not_found");

        when(sessionMapper.selectOne(any())).thenReturn(new SessionEntity());
        when(messageMapper.listMainRunMessages("sess_1", null, 3))
                .thenReturn(List.of(
                        msg("m3", 3, ConversationMessageRole.ASSISTANT, "Hi"),
                        msg("m2", 2, ConversationMessageRole.USER, "Hello"),
                        msg("m1", 1, ConversationMessageRole.USER, "Old")));

        ConversationMessageListResponse resp = service.listConversation("sess_1", "u1", null, 2);
        assertThat(resp.items()).hasSize(2);
        assertThat(resp.items().get(0).sequence()).isEqualTo(2L);
        assertThat(resp.items().get(1).sequence()).isEqualTo(3L);
        assertThat(resp.items().get(0).parts()).hasSize(4);
        assertThat(resp.nextBeforeSequence()).isEqualTo(2L);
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
        assertThatThrownBy(() -> MessageModels.projectParts(List.of(new ToolResultPart(
                "tc1", ToolResultStatus.OK, null,
                List.of(new ArtifactRef("f1", "a", null, "t", -1L))))))
                .isInstanceOf(DomainException.class)
                .hasMessage("stored_message_invalid");

        List<MessagePart> parts = List.of(
                new TextPart("Line 1"),
                new TextPart("Line 2"),
                new ToolCallsPart(List.of(
                        new OpenAiToolCall("call_1", "function", new OpenAiFunctionCall(null, "{\"k\":1}")))));
        assertThat(MessageModels.extractText(parts)).isEqualTo("Line 1\nLine 2");
        assertThat(MessageModels.extractText(null)).isEmpty();
        assertThat(MessageModels.extractToolCalls(parts)).hasSize(1);
        assertThat(MessageModels.extractToolCalls(null)).isEmpty();
        assertThat(MessageModels.findToolCallArgumentsJson(parts, "call_1")).isEqualTo("{\"k\":1}");
        assertThat(MessageModels.findToolCallArgumentsJson(parts, "missing")).isNull();
        assertThat(MessageModels.findToolCallArgumentsJson(null, "call_1")).isNull();
    }
}
