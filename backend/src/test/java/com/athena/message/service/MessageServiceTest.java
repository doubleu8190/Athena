package com.athena.message.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.athena.message.entity.ConversationMessageEntity;
import com.athena.message.mapper.ConversationMessageMapper;
import com.athena.message.model.MessageModels;
import com.athena.message.model.MessageModels.ConversationMessageListResponse;
import com.athena.session.entity.SessionEntity;
import com.athena.session.mapper.SessionMapper;
import com.athena.web.DomainException;
import java.time.Instant;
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

    private static ConversationMessageEntity msg(String id, long seq, String role, String text) {
        ConversationMessageEntity e = new ConversationMessageEntity();
        e.setId(id);
        e.setSessionId("sess_1");
        e.setRunId("run_1");
        e.setSequence(seq);
        e.setRole(role);
        e.setStatus("completed");
        e.setHasReasoning(true);
        e.setParts(List.of(
                Map.of("type", "text", "text", text),
                Map.of("type", "file_ref", "file_id", "f1", "filename", "a.txt", "mime_type", "text/plain", "size_bytes", 12),
                Map.of("type", "tool_call", "tool_call_id", "tc1", "name", "search", "arguments", Map.of("q", "abc")),
                Map.of("type", "tool_result", "tool_call_id", "tc1", "status", "ok", "output", "done",
                        "artifacts", List.of(Map.of("file_id", "f2", "filename", "out.csv", "label", "Report", "mime_type", "text/csv", "size_bytes", 100)))));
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
                .thenReturn(List.of(msg("m3", 3, "assistant", "Hi"), msg("m2", 2, "user", "Hello"), msg("m1", 1, "user", "Old")));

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
        assertThatThrownBy(() -> MessageModels.projectParts(List.of("not_a_map")))
                .isInstanceOf(DomainException.class)
                .hasMessage("stored_message_invalid");
        assertThatThrownBy(() -> MessageModels.projectParts(List.of(Map.of("type", 123))))
                .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> MessageModels.projectParts(List.of(Map.of("type", "unknown"))))
                .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> MessageModels.projectParts(List.of(Map.of(
                "type", "tool_result", "tool_call_id", "tc1", "status", "ok", "artifacts", "not_a_list"))))
                .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> MessageModels.projectParts(List.of(Map.of(
                "type", "tool_result", "tool_call_id", "tc1", "status", "ok",
                "artifacts", List.of(Map.of("file_id", "f1", "filename", "a", "mime_type", "t", "size_bytes", -1))))))
                .isInstanceOf(DomainException.class);

        List<Object> parts = List.of(
                Map.of("type", "text", "text", "Line 1"),
                Map.of("type", "text", "text", "Line 2"),
                Map.of("type", "tool_calls", "tool_calls", List.of(
                        Map.of("id", "call_1", "function", Map.of("arguments", "{\"k\":1}")))));
        assertThat(MessageModels.extractText(parts)).isEqualTo("Line 1\nLine 2");
        assertThat(MessageModels.extractText(null)).isEmpty();
        assertThat(MessageModels.extractToolCalls(parts)).hasSize(1);
        assertThat(MessageModels.extractToolCalls(null)).isEmpty();
        assertThat(MessageModels.findToolCallArgumentsJson(parts, "call_1")).isEqualTo("{\"k\":1}");
        assertThat(MessageModels.findToolCallArgumentsJson(parts, "missing")).isNull();
        assertThat(MessageModels.findToolCallArgumentsJson(null, "call_1")).isNull();
    }
}
