package com.athena.graph.core;

import com.athena.config.JacksonConfig;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.Objects;

public final class JacksonJsonStateCodec<T> implements StateCodec<T> {

    public static final String CODEC_PREFIX = "jackson:";
    public static final String LIST_CODEC_PREFIX = "jackson:list:";

    private final String codecId;
    private final int schemaVersion;
    private final JavaType javaType;
    private final ObjectMapper mapper;

    public JacksonJsonStateCodec(String codecId, int schemaVersion, JavaType javaType) {
        this(codecId, schemaVersion, javaType, JacksonConfig.sharedJsonMapper());
    }

    public JacksonJsonStateCodec(
            String codecId, int schemaVersion, JavaType javaType, ObjectMapper mapper) {
        this.codecId = Objects.requireNonNull(codecId, "codecId");
        this.schemaVersion = schemaVersion;
        this.javaType = Objects.requireNonNull(javaType, "javaType");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
    }

    public static <T> JacksonJsonStateCodec<T> forClass(Class<T> type, int schemaVersion) {
        ObjectMapper mapper = JacksonConfig.sharedJsonMapper();
        return new JacksonJsonStateCodec<>(
                defaultCodecId(type), schemaVersion, mapper.constructType(type), mapper);
    }

    public static <T> JacksonJsonStateCodec<T> forType(
            String codecId, int schemaVersion, TypeReference<T> typeRef) {
        ObjectMapper mapper = JacksonConfig.sharedJsonMapper();
        return new JacksonJsonStateCodec<>(
                codecId, schemaVersion, mapper.constructType(typeRef), mapper);
    }

    public static String defaultCodecId(Class<?> type) {
        return CODEC_PREFIX + type.getName();
    }

    @Override
    public String codecId() {
        return codecId;
    }

    @Override
    public int schemaVersion() {
        return schemaVersion;
    }

    @Override
    public byte[] encode(T value) {
        try {
            return mapper.writeValueAsBytes(value);
        } catch (IOException e) {
            throw new GraphCheckpointException("Failed to encode state for codec " + codecId, e);
        }
    }

    @Override
    public T decode(byte[] bytes, int sourceSchemaVersion) {
        if (sourceSchemaVersion < 1) {
            throw new GraphCheckpointException(
                    "Invalid sourceSchemaVersion " + sourceSchemaVersion + " for codec " + codecId);
        }
        if (sourceSchemaVersion != schemaVersion) {
            throw new GraphCheckpointException(
                    "Schema version mismatch for codec "
                            + codecId
                            + ": expected v"
                            + schemaVersion
                            + " but got v"
                            + sourceSchemaVersion);
        }
        try {
            return mapper.readValue(bytes, javaType);
        } catch (IOException e) {
            throw new GraphCheckpointException(
                    "Failed to decode state for codec "
                            + codecId
                            + " (version="
                            + sourceSchemaVersion
                            + ")",
                    e);
        }
    }
}
