package com.athena.graph.core;

public interface StateCodec<T> {

    String codecId();

    int schemaVersion();

    byte[] encode(T value);

    T decode(byte[] bytes, int sourceSchemaVersion);
}
