package com.athena.config.typehandler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.pgvector.PGvector;
import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.type.JdbcType;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PGobject;

class TypeHandlersTest {

    @Test
    void jsonbTypeHandlers_roundTripAndErrorHandling() throws Exception {
        JsonbMapTypeHandler mapHandler = new JsonbMapTypeHandler();
        JsonbListTypeHandler listHandler = new JsonbListTypeHandler();
        JsonNodeTypeHandler nodeHandler = new JsonNodeTypeHandler();

        PreparedStatement ps = mock(PreparedStatement.class);
        mapHandler.setNonNullParameter(ps, 1, Map.of("k", "v"), JdbcType.OTHER);
        verify(ps).setObject(eq(1), any(PGobject.class));

        ResultSet rs = mock(ResultSet.class);
        when(rs.getString("col")).thenReturn("{\"a\":1}");
        when(rs.getString(1)).thenReturn("[1,2]");
        CallableStatement cs = mock(CallableStatement.class);
        when(cs.getString(1)).thenReturn("{\"n\":true}");

        assertThat(mapHandler.getNullableResult(rs, "col")).containsEntry("a", 1);
        assertThat(listHandler.getNullableResult(rs, 1)).containsExactly(1, 2);
        JsonNode node = nodeHandler.getNullableResult(cs, 1);
        assertThat(node.get("n").asBoolean()).isTrue();

        when(rs.getString("null_col")).thenReturn(null);
        assertThat(mapHandler.getNullableResult(rs, "null_col")).isNull();

        when(rs.getString("bad_col")).thenReturn("{broken");
        assertThatThrownBy(() -> mapHandler.getNullableResult(rs, "bad_col"))
                .isInstanceOf(SQLException.class);
    }

    @Test
    void pgVectorTypeHandler_handlesPgVectorStringNullAndGenericObject() throws Exception {
        PgVectorTypeHandler handler = new PgVectorTypeHandler();
        PreparedStatement ps = mock(PreparedStatement.class);
        handler.setNonNullParameter(ps, 1, new float[] {0.5f, 1.5f}, JdbcType.OTHER);
        verify(ps).setObject(eq(1), any(PGvector.class));

        ResultSet rs = mock(ResultSet.class);
        when(rs.getObject("v1")).thenReturn(new PGvector(new float[] {1.0f, 2.0f}));
        when(rs.getObject(2)).thenReturn("[3.0,4.0]");
        when(rs.getObject("v_null")).thenReturn(null);

        CallableStatement cs = mock(CallableStatement.class);
        when(cs.getObject(1)).thenReturn(new Object() {
            @Override
            public String toString() {
                return "[5.0,6.0]";
            }
        });

        assertThat(handler.getNullableResult(rs, "v1")).containsExactly(1.0f, 2.0f);
        assertThat(handler.getNullableResult(rs, 2)).containsExactly(3.0f, 4.0f);
        assertThat(handler.getNullableResult(rs, "v_null")).isNull();
        assertThat(handler.getNullableResult(cs, 1)).containsExactly(5.0f, 6.0f);
    }
}
