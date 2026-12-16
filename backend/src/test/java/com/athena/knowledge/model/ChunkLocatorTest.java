package com.athena.knowledge.model;

import static org.assertj.core.api.Assertions.assertThat;

import com.athena.config.JacksonConfig;
import com.athena.knowledge.KnowledgeIntegrationTestSupport;
import com.athena.knowledge.enums.ChunkLocatorKind;
import com.athena.knowledge.model.KnowledgeModels.ChunkLocator;
import com.athena.knowledge.typehandler.ChunkLocatorTypeHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.apache.ibatis.type.JdbcType;
import org.junit.jupiter.api.Test;

/**
 * ChunkLocator 序列化/反序列化兼容性与 ChunkLocatorTypeHandler 真实 PostgreSQL JSONB 往返测试。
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
    void typeHandlerWritesJsonbPgObjectAndReadsBackOnRealPostgres() throws Exception {
        KnowledgeIntegrationTestSupport.withIsolatedPg(
                "kb_locator",
                ctx -> {
                    try (Connection conn = ctx.dataSource().getConnection()) {
                        ChunkLocatorTypeHandler handler = new ChunkLocatorTypeHandler();
                        ChunkLocator locator = ChunkLocator.ocr(3, "media_42");
                        try (PreparedStatement ps = conn.prepareStatement("SELECT ? AS locator")) {
                            handler.setNonNullParameter(ps, 1, locator, JdbcType.OTHER);
                            try (ResultSet rs = ps.executeQuery()) {
                                assertThat(rs.next()).isTrue();
                                assertThat(handler.getNullableResult(rs, "locator"))
                                        .isEqualTo(locator);
                                assertThat(handler.getNullableResult(rs, 1)).isEqualTo(locator);
                            }
                        }
                        try (PreparedStatement ps =
                                        conn.prepareStatement("SELECT NULL::jsonb AS locator");
                                ResultSet rs = ps.executeQuery()) {
                            assertThat(rs.next()).isTrue();
                            assertThat(handler.getNullableResult(rs, "locator")).isNull();
                        }
                    }
                });
    }
}
