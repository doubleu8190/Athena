package com.athena.knowledge.model;

import com.athena.knowledge.enums.ChunkLocatorKind;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.athena.config.JacksonConfig;
import com.athena.knowledge.model.KnowledgeModels.ChunkLocator;
import com.athena.knowledge.typehandler.ChunkLocatorTypeHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.apache.ibatis.type.JdbcType;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.postgresql.util.PGobject;

/**
 * ChunkLocator 序列化/反序列化兼容性与 ChunkLocatorTypeHandler 单元测试。
 */
class ChunkLocatorTest {

    private static final ObjectMapper JSONB_MAPPER = JacksonConfig.createJsonbMapper();

    @Test
    void serializesSnakeCaseOmittingNullsAndRoundTrips() throws Exception {
        ChunkLocator markdown = ChunkLocator.markdown(10, 25, "第一章 差旅");
        String json = JSONB_MAPPER.writeValueAsString(markdown);
        JsonNode tree = JSONB_MAPPER.readTree(json);

        assertThat(tree.get("kind").asText()).isEqualTo("markdown");
        assertThat(tree.get("start_line").asInt()).isEqualTo(10);
        assertThat(tree.get("end_line").asInt()).isEqualTo(25);
        assertThat(tree.get("heading").asText()).isEqualTo("第一章 差旅");
        assertThat(tree.has("page")).isFalse();
        assertThat(tree.has("sheet")).isFalse();
        assertThat(tree.has("cell_range")).isFalse();

        ChunkLocator restored = JSONB_MAPPER.readValue(json, ChunkLocator.class);
        assertThat(restored).isEqualTo(markdown);
    }

    @Test
    void deserializesLegacyFullNullPayloadAndIgnoresUnknownFields() throws Exception {
        String legacyJson =
                """
                {
                  "kind": "xlsx",
                  "page": null,
                  "start_line": null,
                  "end_line": null,
                  "heading": null,
                  "sheet": "Sheet1",
                  "cell_range": "A1:D10",
                  "slide": null,
                  "shape": null,
                  "media_id": null,
                  "legacy_extra": "ignored"
                }
                """;
        ChunkLocator parsed = JSONB_MAPPER.readValue(legacyJson, ChunkLocator.class);
        assertThat(parsed).isEqualTo(ChunkLocator.officeSheet("Sheet1", "A1:D10"));
    }

    @Test
    void defaultsBlankOrMissingKindToText() throws Exception {
        ChunkLocator emptyObj = JSONB_MAPPER.readValue("{}", ChunkLocator.class);
        assertThat(emptyObj.kind()).isEqualTo(ChunkLocatorKind.TEXT);

        ChunkLocator blankKind = new ChunkLocator((ChunkLocatorKind) null);
        assertThat(blankKind.kind()).isEqualTo(ChunkLocatorKind.TEXT);
    }

    @Test
    void typeHandlerWritesJsonbPgObjectAndReadsBack() throws Exception {
        ChunkLocatorTypeHandler handler = new ChunkLocatorTypeHandler();
        PreparedStatement ps = mock(PreparedStatement.class);
        ChunkLocator locator = ChunkLocator.ocr(3, "media_42");

        handler.setNonNullParameter(ps, 1, locator, JdbcType.OTHER);
        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(ps).setObject(eq(1), captor.capture());

        assertThat(captor.getValue()).isInstanceOf(PGobject.class);
        PGobject pgObject = (PGobject) captor.getValue();
        assertThat(pgObject.getType()).isEqualTo("jsonb");

        ResultSet rs = mock(ResultSet.class);
        when(rs.getString("locator")).thenReturn(pgObject.getValue());
        assertThat(handler.getNullableResult(rs, "locator")).isEqualTo(locator);

        when(rs.getString("locator")).thenReturn(null);
        assertThat(handler.getNullableResult(rs, "locator")).isNull();
    }
}
