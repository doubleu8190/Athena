package com.athena.message.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.athena.config.JacksonConfig;
import com.athena.message.MessagePostgresTestSupport;
import com.athena.message.enums.ToolResultStatus;
import com.athena.message.model.MessagePart.ArtifactRef;
import com.athena.message.model.MessagePart.FileRefPart;
import com.athena.message.model.MessagePart.OpenAiToolCall;
import com.athena.message.model.MessagePart.ToolCallPart;
import com.athena.message.model.MessagePart.ToolResultPart;
import com.athena.message.model.MessagePart.UnknownPart;
import com.athena.message.typehandler.MessagePartListTypeHandler;
import com.athena.web.DomainException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.type.JdbcType;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class MessagePartTest {

        private static final ObjectMapper JSONB_MAPPER = JacksonConfig.createJsonbMapper();
        private static final TypeReference<List<MessagePart>> PART_LIST_TYPE = new TypeReference<>() {
        };

        @Test
        void jsonbRoundTrip_supportsAllKnownPartTypesWithSnakeCaseFieldsInPostgres() throws Exception {
                MessagePostgresTestSupport.withIsolatedSchema(
                                "msg_part_jsonb",
                                ctx -> {
                                        MessagePartListTypeHandler handler = new MessagePartListTypeHandler();
                                        List<MessagePart> original = List.of(
                                                        MessagePart.text("Hello"),
                                                        new FileRefPart("f1", "doc.pdf", "application/pdf", 2048L),
                                                        new ToolCallPart("tc1", "search", Map.of("q", "athena")),
                                                        new ToolResultPart(
                                                                        "tc1",
                                                                        ToolResultStatus.COMPLETED,
                                                                        "ok",
                                                                        List.of(
                                                                                        new ArtifactRef(
                                                                                                        "f2",
                                                                                                        "out.csv",
                                                                                                        "Report",
                                                                                                        "text/csv",
                                                                                                        128L))),
                                                        MessagePart.toolCalls(
                                                                        List.of(
                                                                                        OpenAiToolCall.function(
                                                                                                        "call_1",
                                                                                                        "lookup",
                                                                                                        "{\"id\":1}"))));

                                        try (Connection conn = ctx.dataSource().getConnection();
                                                        Statement stmt = conn.createStatement()) {
                                                stmt.execute(
                                                                "CREATE TABLE test_message_parts (id INT PRIMARY KEY, parts JSONB)");
                                                try (PreparedStatement ps = conn.prepareStatement(
                                                                "INSERT INTO test_message_parts (id, parts) VALUES (?, ?)")) {
                                                        ps.setInt(1, 1);
                                                        handler.setNonNullParameter(ps, 2, original, JdbcType.OTHER);
                                                        ps.executeUpdate();
                                                }

                                                try (PreparedStatement ps = conn.prepareStatement(
                                                                "SELECT parts::text AS parts_text, parts"
                                                                                + " FROM test_message_parts WHERE id = 1");
                                                                ResultSet rs = ps.executeQuery()) {
                                                        assertThat(rs.next()).isTrue();
                                                        String json = rs.getString("parts_text");
                                                        assertThat(json)
                                                                        .contains("\"type\": \"text\"")
                                                                        .contains("\"type\": \"file_ref\"")
                                                                        .contains("\"file_id\": \"f1\"")
                                                                        .contains("\"size_bytes\": 2048")
                                                                        .contains("\"type\": \"tool_call\"")
                                                                        .contains("\"tool_call_id\": \"tc1\"")
                                                                        .contains("\"type\": \"tool_result\"")
                                                                        .contains("\"mime_type\": \"text/csv\"")
                                                                        .contains("\"type\": \"tool_calls\"");

                                                        List<MessagePart> restored = handler.getNullableResult(rs,
                                                                        "parts");
                                                        assertThat(restored).isEqualTo(original);
                                                        assertThat(MessageModels.extractText(restored))
                                                                        .isEqualTo("Hello");
                                                        assertThat(MessageModels.findToolCallArgumentsJson(restored,
                                                                        "call_1"))
                                                                        .isEqualTo("{\"id\":1}");
                                                }
                                        }
                                });
        }

        @Test
        void unknownOrMalformedStoredType_deserializesToUnknownPartAndProjectsAs422() throws Exception {
                String rawJson = """
                                [
                                  {"type": "legacy_widget", "foo": "bar"},
                                  {"type": 123},
                                  {"no_type": true}
                                ]
                                """;
                List<MessagePart> parts = JSONB_MAPPER.readValue(rawJson, PART_LIST_TYPE);
                assertThat(parts).hasSize(3).allSatisfy(p -> assertThat(p).isInstanceOf(UnknownPart.class));

                assertThatThrownBy(() -> MessageModels.projectParts(parts))
                                .isInstanceOf(DomainException.class)
                                .satisfies(
                                                ex -> {
                                                        DomainException de = (DomainException) ex;
                                                        assertThat(de.getStatus())
                                                                        .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                                                        assertThat(de.getCode()).isEqualTo("stored_message_invalid");
                                                });
        }

        @Test
        void storedToolResultWithNegativeArtifactSize_deserializesCleanlyAndFailsWith422OnProjection()
                        throws Exception {
                String rawJson = """
                                [
                                  {
                                    "type": "tool_result",
                                    "tool_call_id": "tc1",
                                    "status": "ok",
                                    "artifacts": [
                                      {"file_id": "f1", "filename": "a.txt", "mime_type": "text/plain", "size_bytes": -1}
                                    ]
                                  }
                                ]
                                """;
                List<MessagePart> parts = JSONB_MAPPER.readValue(rawJson, PART_LIST_TYPE);
                assertThat(parts).hasSize(1);
                assertThat(parts.get(0)).isInstanceOf(ToolResultPart.class);

                assertThatThrownBy(() -> MessageModels.projectParts(parts))
                                .isInstanceOf(DomainException.class)
                                .hasMessage("stored_message_invalid");
        }

        @Test
        void internalToolCallsPart_isRejectedByPublicProjection() {
                List<MessagePart> internalParts = List
                                .of(MessagePart.toolCalls(List.of(OpenAiToolCall.function("c1", "fn", "{}"))));
                assertThatThrownBy(() -> MessageModels.projectParts(internalParts))
                                .isInstanceOf(DomainException.class)
                                .hasMessage("stored_message_invalid");
        }
}
