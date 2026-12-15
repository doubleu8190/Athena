package com.athena.config.typehandler;

import com.athena.config.JacksonConfig;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;
import org.postgresql.util.PGobject;

public class JsonbTypeHandler<T> extends BaseTypeHandler<T> {

    private static final ObjectMapper MAPPER = JacksonConfig.createJsonbMapper();

    private final JavaType javaType;
    private final ObjectWriter objectWriter;

    public JsonbTypeHandler(Class<T> type) {
        this.javaType = MAPPER.constructType(type);
        this.objectWriter = MAPPER.writerFor(this.javaType);
    }

    protected JsonbTypeHandler(TypeReference<T> typeReference) {
        this.javaType = MAPPER.constructType(typeReference);
        this.objectWriter = MAPPER.writerFor(typeReference);
    }

    protected static ObjectMapper jsonbMapper() {
        return MAPPER;
    }

    protected String serialize(T parameter) throws JsonProcessingException {
        return objectWriter.writeValueAsString(parameter);
    }

    @Override
    public void setNonNullParameter(PreparedStatement ps, int i, T parameter, JdbcType jdbcType)
            throws SQLException {
        PGobject pgObject = new PGobject();
        pgObject.setType("jsonb");
        try {
            pgObject.setValue(serialize(parameter));
        } catch (JsonProcessingException e) {
            throw new SQLException("Failed to serialize JSONB parameter", e);
        }
        ps.setObject(i, pgObject);
    }

    @Override
    public T getNullableResult(ResultSet rs, String columnName) throws SQLException {
        return parseJson(rs.getString(columnName));
    }

    @Override
    public T getNullableResult(ResultSet rs, int columnIndex) throws SQLException {
        return parseJson(rs.getString(columnIndex));
    }

    @Override
    public T getNullableResult(CallableStatement cs, int columnIndex) throws SQLException {
        return parseJson(cs.getString(columnIndex));
    }

    private T parseJson(String raw) throws SQLException {
        if (raw == null) {
            return null;
        }
        try {
            return MAPPER.readValue(raw, javaType);
        } catch (JsonProcessingException e) {
            throw new SQLException("Failed to deserialize JSONB column", e);
        }
    }
}
